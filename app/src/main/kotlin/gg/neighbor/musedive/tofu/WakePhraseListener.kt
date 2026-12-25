// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.tofu

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * On-device wake-phrase listener for "hey Tofu" built on Android's SpeechRecognizer.
 * Free, zero paid APIs, zero secret keys. Immediately cancels and releases the mic whenever
 * [shouldContinue] becomes false (paused, muted, blocked app, or Tofu speaking).
 */
class WakePhraseListener(private val context: Context) {
    enum class Result { DETECTED, CANCELLED, UNAVAILABLE }

    private val audio = context.getSystemService(AudioManager::class.java)

    fun isAvailable(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            return true
        }
        return SpeechRecognizer.isRecognitionAvailable(context)
    }

    /**
     * Waits until "hey Tofu" is recognized or [shouldContinue] returns false.
     * Runs short SpeechRecognizer sessions in a loop with clean teardown between cycles.
     */
    suspend fun awaitWakePhrase(
        sensitivity: () -> WakeSensitivity,
        shouldContinue: () -> Boolean,
        recentReply: () -> String,
        onLevel: (Float) -> Unit,
    ): Result {
        if (!isAvailable()) return Result.UNAVAILABLE
        while (shouldContinue()) {
            val cycle = runSingleCycle(sensitivity, shouldContinue, recentReply, onLevel)
            onLevel(0f)
            when (cycle) {
                Result.DETECTED -> return Result.DETECTED
                Result.UNAVAILABLE -> return Result.UNAVAILABLE
                Result.CANCELLED -> {
                    if (!shouldContinue()) return Result.CANCELLED
                    // Brief pause between Android SpeechRecognizer cycles to avoid busy-looping on errors/silence.
                    delay(RESTART_GAP_MS)
                }
            }
        }
        return Result.CANCELLED
    }

    private suspend fun runSingleCycle(
        sensitivity: () -> WakeSensitivity,
        shouldContinue: () -> Boolean,
        recentReply: () -> String,
        onLevel: (Float) -> Unit,
    ): Result = coroutineScope {
        val outcome = CompletableDeferred<Result>()
        val recognizer = withContext(Dispatchers.Main) {
            runCatching { createRecognizer() }.getOrNull()
        } ?: return@coroutineScope Result.UNAVAILABLE

        val watchdog = launch {
            while (isActive && !outcome.isCompleted) {
                if (!shouldContinue()) {
                    outcome.complete(Result.CANCELLED)
                    break
                }
                delay(GATE_POLL_MS)
            }
        }

        try {
            withContext(Dispatchers.Main) {
                if (!shouldContinue()) {
                    outcome.complete(Result.CANCELLED)
                    return@withContext
                }
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) {
                        val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        onLevel(norm * 0.45f)
                    }
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit

                    override fun onPartialResults(partialResults: Bundle?) {
                        checkBundle(partialResults, isPartial = true)
                    }

                    override fun onResults(results: Bundle?) {
                        checkBundle(results, isPartial = false)
                        if (!outcome.isCompleted) outcome.complete(Result.CANCELLED)
                    }

                    override fun onError(error: Int) {
                        val res = if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                            Result.CANCELLED
                        } else {
                            Result.CANCELLED
                        }
                        if (!outcome.isCompleted) outcome.complete(res)
                    }

                    private fun checkBundle(bundle: Bundle?, isPartial: Boolean) {
                        if (bundle == null || outcome.isCompleted || !shouldContinue()) return
                        val texts = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val scores = bundle.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                        val matched = WakePhraseMatcher.matches(
                            hypotheses = texts,
                            confidences = scores,
                            sensitivity = sensitivity(),
                            mediaPlaying = isMediaPlaybackActive(),
                            isPartial = isPartial,
                            recentReplyText = recentReply(),
                        )
                        if (matched) outcome.complete(Result.DETECTED)
                    }
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 4)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                }
                runCatching { recognizer.startListening(intent) }.onFailure {
                    if (!outcome.isCompleted) outcome.complete(Result.UNAVAILABLE)
                }
            }
            outcome.await()
        } finally {
            watchdog.cancel()
            withContext(Dispatchers.Main) {
                runCatching { recognizer.cancel() }
                runCatching { recognizer.destroy() }
            }
        }
    }

    private fun createRecognizer(): SpeechRecognizer? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        }
        if (SpeechRecognizer.isRecognitionAvailable(context)) {
            return SpeechRecognizer.createSpeechRecognizer(context)
        }
        return null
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
        const val GATE_POLL_MS = 200L
        const val RESTART_GAP_MS = 350L
    }
}
