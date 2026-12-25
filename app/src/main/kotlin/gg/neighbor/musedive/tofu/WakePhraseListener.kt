// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.tofu

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Silent two-stage wake-phrase detector for "hey Tofu":
 * 1. Listens silently via AudioRecord + adaptive VAD (zero SpeechRecognizer ding-dong chimes during silence).
 * 2. When a short spoken phrase is captured, pipes the 16 kHz PCM directly into Android's SpeechRecognizer
 *    via EXTRA_AUDIO_SOURCE (API 33+, completely silent) to check for "hey Tofu".
 * 3. If wake recognition is unsupported or fails repeatedly, fails quietly once instead of looping chimes.
 */
class WakePhraseListener(private val context: Context) {
    sealed class Result {
        /** Wake phrase heard. [followUpPcm] is non-null only if a full command was spoken in the same breath. */
        data class Detected(val followUpPcm: ShortArray? = null) : Result()
        data object Cancelled : Result()
        data object Unavailable : Result()
    }

    private enum class PipeOutcome { MATCHED, NO_MATCH, UNSUPPORTED, CANCELLED }

    private val audio = context.getSystemService(AudioManager::class.java)

    fun isAvailable(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return true
        return SpeechRecognizer.isRecognitionAvailable(context)
    }

    suspend fun awaitWakePhrase(
        sensitivity: () -> WakeSensitivity,
        shouldContinue: () -> Boolean,
        recentReply: () -> String,
        onLevel: (Float) -> Unit,
    ): Result {
        if (!isAvailable() || !permitted()) return Result.Unavailable
        var preferOnDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        var unsupportedCount = 0

        while (shouldContinue()) {
            val clip = captureCandidatePhrase(shouldContinue, onLevel)
            if (!shouldContinue()) return Result.Cancelled
            if (clip == null || clip.isEmpty()) {
                delay(IDLE_RETRY_MS)
                continue
            }

            val (outcome, followUp) = recognizeClipSilently(
                pcm = clip,
                useOnDevice = preferOnDevice,
                sensitivity = sensitivity(),
                recentReply = recentReply(),
                shouldContinue = shouldContinue,
            )
            when (outcome) {
                PipeOutcome.MATCHED -> return Result.Detected(followUp)
                PipeOutcome.NO_MATCH -> {
                    unsupportedCount = 0
                }
                PipeOutcome.CANCELLED -> return Result.Cancelled
                PipeOutcome.UNSUPPORTED -> {
                    // Try the alternate recognizer once (e.g. default recognizer if on-device lacks model);
                    // if that also fails, fail quietly once instead of looping.
                    if (preferOnDevice && SpeechRecognizer.isRecognitionAvailable(context)) {
                        preferOnDevice = false
                        val (retryOutcome, retryFollowUp) = recognizeClipSilently(
                            pcm = clip,
                            useOnDevice = false,
                            sensitivity = sensitivity(),
                            recentReply = recentReply(),
                            shouldContinue = shouldContinue,
                        )
                        if (retryOutcome == PipeOutcome.MATCHED) return Result.Detected(retryFollowUp)
                        if (retryOutcome == PipeOutcome.NO_MATCH) {
                            unsupportedCount = 0
                            continue
                        }
                    }
                    unsupportedCount++
                    if (unsupportedCount >= MAX_UNSUPPORTED_ERRORS) {
                        return Result.Unavailable
                    }
                    delay(ERROR_BACKOFF_MS)
                }
            }
        }
        return Result.Cancelled
    }

    private fun permitted(): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * Stage 1: Silently captures a short spoken phrase (0.3s–3.0s) with 400ms pre-roll and 600ms end-silence.
     * Never starts Android's SpeechRecognizer during silence, eliminating all ding-dong chime loops.
     */
    @SuppressLint("MissingPermission")
    private suspend fun captureCandidatePhrase(
        shouldContinue: () -> Boolean,
        onLevel: (Float) -> Unit,
    ): ShortArray? = withContext(Dispatchers.IO) {
        if (!permitted() || !shouldContinue()) return@withContext null
        val block = SAMPLE_RATE / 10 // 100 ms
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, block * 2 * 4),
            )
        }.getOrNull() ?: return@withContext null
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return@withContext null
        }
        val aec = if (AcousticEchoCanceler.isAvailable()) {
            runCatching { AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true } }.getOrNull()
        } else null
        val ns = if (NoiseSuppressor.isAvailable()) {
            runCatching { NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true } }.getOrNull()
        } else null

        val preRoll = ArrayDeque<ShortArray>()
        var preRollSamples = 0
        val captured = ArrayList<ShortArray>()
        var inSpeech = false
        var speechSamples = 0
        var silenceSamples = 0
        var utteranceSamples = 0
        var seenSamples = 0
        var noiseFloor = 180.0

        try {
            recorder.startRecording()
            val buf = ShortArray(block)
            while (currentCoroutineContext().isActive && shouldContinue()) {
                val n = recorder.read(buf, 0, block)
                if (n <= 0) break
                val chunk = buf.copyOf(n)
                seenSamples += n
                if (gg.neighbor.musedive.cue.Tones.isRecentlyPlaying() && !inSpeech) {
                    preRoll.clear()
                    preRollSamples = 0
                    onLevel(0f)
                    continue
                }
                val rms = ContinuousVad.rms(chunk)
                val zcr = ContinuousVad.zcr(chunk)
                val threshold = (noiseFloor * 2.5).coerceIn(360.0, 1800.0)
                val isVoice = seenSamples >= SAMPLE_RATE / 4 && rms >= threshold && zcr in 0.015..0.36
                val level = ((rms - noiseFloor) / 3000.0).toFloat().coerceIn(0f, 1f)

                if (!inSpeech) {
                    if (isVoice) {
                        inSpeech = true
                        speechSamples = n
                        silenceSamples = 0
                        captured.clear()
                        for (p in preRoll) captured += p
                        captured += chunk
                        utteranceSamples = preRollSamples + n
                        onLevel(level * 0.6f)
                    } else {
                        val alpha = if (seenSamples < SAMPLE_RATE / 4) 0.25 else 0.06
                        noiseFloor = (noiseFloor * (1.0 - alpha) + rms * alpha).coerceIn(80.0, 900.0)
                        if (seenSamples >= SAMPLE_RATE / 4) {
                            preRoll.addLast(chunk)
                            preRollSamples += n
                            while (preRollSamples > SAMPLE_RATE * 3 / 10 && preRoll.size > 1) {
                                preRollSamples -= preRoll.removeFirst().size
                            }
                        }
                        onLevel(level * 0.2f)
                    }
                    continue
                }

                captured += chunk
                utteranceSamples += n
                if (isVoice) {
                    speechSamples += n
                    silenceSamples = 0
                    onLevel(level * 0.7f)
                } else {
                    silenceSamples += n
                    onLevel(level * 0.2f)
                }

                // Short end-silence (600ms) or 3.2s cap so "hey Tofu" triggers promptly.
                if (silenceSamples >= SAMPLE_RATE * 6 / 10 || utteranceSamples >= SAMPLE_RATE * 32 / 10) {
                    if (speechSamples >= SAMPLE_RATE / 4) { // >= 250ms of actual voice
                        val pcm = ShortArray(utteranceSamples)
                        var pos = 0
                        for (part in captured) {
                            part.copyInto(pcm, pos)
                            pos += part.size
                        }
                        if (ContinuousVad.containsRealSpeech(pcm, SAMPLE_RATE)) {
                            onLevel(0f)
                            return@withContext pcm
                        }
                    }
                    // Too short / tap noise: reset quietly and keep watching.
                    inSpeech = false
                    speechSamples = 0
                    silenceSamples = 0
                    utteranceSamples = 0
                    captured.clear()
                }
            }
        } finally {
            onLevel(0f)
            runCatching { recorder.stop() }
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            recorder.release()
        }
        null
    }

    /**
     * Stage 2: Pipes the captured 16 kHz PCM clip silently into Android's SpeechRecognizer via EXTRA_AUDIO_SOURCE (API 33+).
     */
    private suspend fun recognizeClipSilently(
        pcm: ShortArray,
        useOnDevice: Boolean,
        sensitivity: WakeSensitivity,
        recentReply: String,
        shouldContinue: () -> Boolean,
    ): Pair<PipeOutcome, ShortArray?> = coroutineScope {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return@coroutineScope PipeOutcome.UNSUPPORTED to null
        }
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull()
            ?: return@coroutineScope PipeOutcome.UNSUPPORTED to null
        val readEnd = pipe[0]
        val writeEnd = pipe[1]

        val outcome = CompletableDeferred<Pair<PipeOutcome, ShortArray?>>()
        val recognizer = withContext(Dispatchers.Main) {
            runCatching {
                if (useOnDevice && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(context)
                }
            }.getOrNull()
        }
        if (recognizer == null) {
            runCatching { readEnd.close() }
            runCatching { writeEnd.close() }
            return@coroutineScope PipeOutcome.UNSUPPORTED to null
        }

        // Write 16-bit little-endian PCM + 300ms trailing silence into the pipe and close writeEnd to signal EOF.
        val writerJob = launch(Dispatchers.IO) {
            runCatching {
                val pad = ShortArray(SAMPLE_RATE * 3 / 10)
                val totalBytes = (pcm.size + pad.size) * 2
                val bb = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN)
                for (s in pcm) bb.putShort(s)
                for (s in pad) bb.putShort(s)
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { out ->
                    out.write(bb.array())
                    out.flush()
                }
            }.onFailure {
                runCatching { writeEnd.close() }
            }
        }

        try {
            withContext(Dispatchers.Main) {
                if (!shouldContinue()) {
                    outcome.complete(PipeOutcome.CANCELLED to null)
                    return@withContext
                }
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit

                    override fun onPartialResults(partialResults: Bundle?) {
                        if (partialResults == null || outcome.isCompleted) return
                        val texts = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val matched = WakePhraseMatcher.matches(
                            hypotheses = texts,
                            confidences = null,
                            sensitivity = sensitivity,
                            mediaPlaying = isMediaPlaybackActive(),
                            isPartial = true,
                            recentReplyText = recentReply,
                        )
                        if (matched && WakePhraseMatcher.trailingCommand(texts).isEmpty()) {
                            outcome.complete(PipeOutcome.MATCHED to null)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        if (outcome.isCompleted) return
                        val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                        val matched = WakePhraseMatcher.matches(
                            hypotheses = texts,
                            confidences = scores,
                            sensitivity = sensitivity,
                            mediaPlaying = isMediaPlaybackActive(),
                            isPartial = false,
                            recentReplyText = recentReply,
                        )
                        if (matched) {
                            val followUp = if (WakePhraseMatcher.trailingCommand(texts).isNotEmpty()) pcm else null
                            outcome.complete(PipeOutcome.MATCHED to followUp)
                        } else {
                            outcome.complete(PipeOutcome.NO_MATCH to null)
                        }
                    }

                    override fun onError(error: Int) {
                        if (outcome.isCompleted) return
                        val res = when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> PipeOutcome.NO_MATCH
                            else -> PipeOutcome.UNSUPPORTED
                        }
                        outcome.complete(res to null)
                    }
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readEnd)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
                }
                runCatching { recognizer.startListening(intent) }.onFailure {
                    if (!outcome.isCompleted) outcome.complete(PipeOutcome.UNSUPPORTED to null)
                }
            }

            withTimeoutOrNull(RECOGNIZE_TIMEOUT_MS) { outcome.await() } ?: (PipeOutcome.NO_MATCH to null)
        } finally {
            writerJob.cancel()
            withContext(Dispatchers.Main) {
                runCatching { recognizer.cancel() }
                runCatching { recognizer.destroy() }
            }
            runCatching { readEnd.close() }
        }
    }

    private fun isMediaPlaybackActive(): Boolean {
        if (audio.isMusicActive) return true
        return runCatching {
            audio.activePlaybackConfigurations.any { cfg ->
                val usage = cfg.audioAttributes.usage
                usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME
            }
        }.getOrDefault(false)
    }

    private companion object {
        const val SAMPLE_RATE = 16000
        const val IDLE_RETRY_MS = 200L
        const val ERROR_BACKOFF_MS = 1000L
        const val RECOGNIZE_TIMEOUT_MS = 4500L
        const val MAX_UNSUPPORTED_ERRORS = 2
    }
}
