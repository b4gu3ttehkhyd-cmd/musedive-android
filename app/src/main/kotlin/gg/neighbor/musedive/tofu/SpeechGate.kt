// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.tofu

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Silent on-device pre-send speech verification for hands-free listening.
 *
 * Pipes captured 16 kHz PCM into Android's on-device SpeechRecognizer via EXTRA_AUDIO_SOURCE (API 33+,
 * zero system chimes) before uploading audio to Muse. Drops unclear audio, non-English/background media
 * snippets (e.g. "Gracias"), known ASR hallucinations ("Thank you.", "Thanks for watching"), and echoes
 * of Tofu's own recent spoken reply.
 *
 * If on-device recognition is unavailable on the device, fails open to acoustic VAD + AEC checks so
 * hands-free listening keeps working.
 */
class SpeechGate(private val context: Context) {
    private enum class PipeVerdict { ALLOW, DROP, UNAVAILABLE }

    @Volatile private var everGotResult = false
    @Volatile private var unsupportedStreak = 0
    @Volatile private var backoffUntilMs = 0L

    /**
     * Returns true if [pcm] looks like clear speech intended for Tofu, false if it should be dropped silently.
     */
    suspend fun shouldSend(
        pcm: ShortArray,
        mediaPlaying: Boolean,
        recentReply: String,
    ): Boolean {
        if (pcm.isEmpty()) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return true
        if (SystemClock.uptimeMillis() < backoffUntilMs) return true

        val trimmed = trimSilenceForAsr(pcm)
        val strongNearField = !mediaPlaying && isStrongNearFieldSpeech(trimmed)
        return when (verifySilentlyOnDevice(trimmed, mediaPlaying, recentReply, strongNearField)) {
            PipeVerdict.ALLOW -> {
                everGotResult = true
                unsupportedStreak = 0
                true
            }
            PipeVerdict.DROP -> {
                unsupportedStreak = 0
                false
            }
            PipeVerdict.UNAVAILABLE -> {
                unsupportedStreak++
                if (unsupportedStreak >= MAX_UNSUPPORTED_STREAK) {
                    backoffUntilMs = SystemClock.uptimeMillis() + UNAVAILABLE_BACKOFF_MS
                }
                true
            }
        }
    }

    private suspend fun verifySilentlyOnDevice(
        pcm: ShortArray,
        mediaPlaying: Boolean,
        recentReply: String,
        strongNearField: Boolean,
    ): PipeVerdict = coroutineScope {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@coroutineScope PipeVerdict.UNAVAILABLE
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull()
            ?: return@coroutineScope PipeVerdict.UNAVAILABLE
        val readEnd = pipe[0]
        val writeEnd = pipe[1]

        val verdict = CompletableDeferred<PipeVerdict>()
        val recognizer = withContext(Dispatchers.Main) {
            runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(context) }.getOrNull()
        }
        if (recognizer == null) {
            runCatching { readEnd.close() }
            runCatching { writeEnd.close() }
            return@coroutineScope PipeVerdict.UNAVAILABLE
        }

        // Write 16-bit little-endian PCM + 250ms trailing silence and close writeEnd to signal EOF.
        val writerJob = launch(Dispatchers.IO) {
            runCatching {
                val pad = ShortArray(SAMPLE_RATE / 4)
                val bb = ByteBuffer.allocate((pcm.size + pad.size) * 2).order(ByteOrder.LITTLE_ENDIAN)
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
                var lastPartial: List<String> = emptyList()
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit

                    override fun onPartialResults(partialResults: Bundle?) {
                        val texts = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        if (texts.isNotEmpty()) lastPartial = texts
                    }

                    override fun onResults(results: Bundle?) {
                        if (verdict.isCompleted) return
                        everGotResult = true
                        val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                        val allow = evaluate(
                            hypotheses = texts,
                            confidences = scores,
                            mediaPlaying = mediaPlaying,
                            recentReply = recentReply,
                        )
                        verdict.complete(if (allow) PipeVerdict.ALLOW else PipeVerdict.DROP)
                    }

                    override fun onError(error: Int) {
                        if (verdict.isCompleted) return
                        if (lastPartial.isNotEmpty()) {
                            everGotResult = true
                            val allow = evaluate(
                                hypotheses = lastPartial,
                                confidences = null,
                                mediaPlaying = mediaPlaying,
                                recentReply = recentReply,
                            )
                            verdict.complete(if (allow) PipeVerdict.ALLOW else PipeVerdict.DROP)
                            return
                        }
                        val res = when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                                // When media is playing, drop unrecognized audio; when quiet and the user spoke
                                // clearly right at the tablet (strongNearField), let Muse's Whisper handle it
                                // instead of Android's smaller on-device ASR silently eating real messages.
                                when {
                                    mediaPlaying -> PipeVerdict.DROP
                                    strongNearField -> PipeVerdict.ALLOW
                                    !everGotResult -> PipeVerdict.UNAVAILABLE
                                    else -> PipeVerdict.DROP
                                }
                            }
                            else -> PipeVerdict.UNAVAILABLE
                        }
                        verdict.complete(res)
                    }
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readEnd)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
                }
                runCatching { recognizer.startListening(intent) }.onFailure {
                    if (!verdict.isCompleted) verdict.complete(PipeVerdict.UNAVAILABLE)
                }
            }

            withTimeoutOrNull(VERIFY_TIMEOUT_MS) { verdict.await() } ?: PipeVerdict.UNAVAILABLE
        } finally {
            writerJob.cancel()
            withContext(Dispatchers.Main) {
                runCatching { recognizer.cancel() }
                runCatching { recognizer.destroy() }
            }
            runCatching { readEnd.close() }
        }
    }

    /** Trims long leading/trailing silence (keeping 200ms margins) so on-device ASR doesn't time out on trailing quiet. */
    private fun trimSilenceForAsr(pcm: ShortArray): ShortArray {
        val frame = SAMPLE_RATE / 20 // 50ms
        if (pcm.size <= frame * 8) return pcm
        val count = pcm.size / frame
        val slice = ShortArray(frame)
        var first = -1
        var last = -1
        for (i in 0 until count) {
            pcm.copyInto(slice, 0, i * frame, (i + 1) * frame)
            if (ContinuousVad.rms(slice) >= 200.0) {
                if (first < 0) first = i
                last = i
            }
        }
        if (first < 0) return pcm
        val start = ((first - 4).coerceAtLeast(0)) * frame
        val end = (((last + 4).coerceAtMost(count)) * frame).coerceAtMost(pcm.size)
        return if (end > start) pcm.copyOfRange(start, end) else pcm
    }

    /** True when the clip has clear, sustained near-field speech energy (not faint background chatter). */
    private fun isStrongNearFieldSpeech(pcm: ShortArray): Boolean {
        val frameSize = SAMPLE_RATE / 10 // 100ms
        if (pcm.size < frameSize * 3) return false
        val count = pcm.size / frameSize
        val slice = ShortArray(frameSize)
        var strongFrames = 0
        var peak = 0.0
        for (i in 0 until count) {
            pcm.copyInto(slice, 0, i * frameSize, (i + 1) * frameSize)
            val r = ContinuousVad.rms(slice)
            val z = ContinuousVad.zcr(slice)
            if (r > peak) peak = r
            if (r >= 520.0 && z in 0.015..0.38) strongFrames++
        }
        return strongFrames >= 3 && peak >= 750.0
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val VERIFY_TIMEOUT_MS = 3500L
        private const val MAX_UNSUPPORTED_STREAK = 2
        private const val UNAVAILABLE_BACKOFF_MS = 60_000L

        private const val MIN_CONFIDENCE_NORMAL = 0.35f
        private const val MIN_CONFIDENCE_MEDIA = 0.60f

        private val BLOCKED_FILLERS = setOf(
            "gracias",
            "muchas gracias",
            "de nada",
            "merci",
            "danke",
            "arigato",
            "ciao",
            "hola",
            "si",
            "thank you",
            "thanks",
            "thank you so much",
            "thanks so much",
            "thank you very much",
            "thank you for watching",
            "thanks for watching",
            "please subscribe",
            "like and subscribe",
            "subscribe",
            "subtitles",
            "subtitles by",
            "captions by",
            "transcribed by",
            "amara",
            "mbc",
            "you",
            "bye",
            "bye bye",
            "uh",
            "um",
            "hmm",
            "hm",
            "mm",
            "mmm",
            "ah",
            "oh",
            "huh",
            "eh",
            "shh",
            "la",
            "na",
            "hey",
        )

        /** Short one-word direct commands still allowed even while reels/video are playing. */
        private val SHORT_DIRECT_COMMANDS = setOf(
            "stop",
            "pause",
            "play",
            "resume",
            "scroll",
            "next",
            "previous",
            "back",
            "home",
            "like",
            "open",
            "close",
            "louder",
            "quieter",
            "mute",
            "unmute",
            "yes",
            "no",
            "cancel",
            "wait",
            "tofu",
            "skip",
            "repeat",
        )

        /**
         * Pure transcript/confidence filter used by [SpeechGate].
         * Rejects unclear audio, low-confidence matches, known phantom/foreign fillers,
         * echoes of Tofu's own recent reply, and stray single words during media playback.
         */
        fun evaluate(
            hypotheses: List<String>,
            confidences: FloatArray?,
            mediaPlaying: Boolean,
            recentReply: String,
        ): Boolean {
            if (hypotheses.isEmpty()) return false
            val primary = normalize(hypotheses[0])
            if (primary.isBlank() || primary.none { it in 'a'..'z' }) return false

            val score = confidences?.getOrNull(0) ?: -1f
            val minConfidence = if (mediaPlaying) MIN_CONFIDENCE_MEDIA else MIN_CONFIDENCE_NORMAL
            // Some OEM on-device recognizers return 0.0f when confidence is unavailable; only gate on positive scores.
            if (score > 0f && score < minConfidence) return false

            if (primary in BLOCKED_FILLERS) return false

            val words = primary.split(' ').filter { it.isNotEmpty() }
            if (words.isEmpty()) return false

            if (isEchoOfRecentReply(primary, words, recentReply)) return false

            if (mediaPlaying) {
                if (words.size == 1 && words[0] !in SHORT_DIRECT_COMMANDS) return false
                if (words.size >= 2 && primary.length < 5) return false
            }

            return true
        }

        private fun isEchoOfRecentReply(primary: String, words: List<String>, recentReply: String): Boolean {
            val replyNorm = normalize(recentReply)
            if (replyNorm.isBlank()) return false
            if (words.size == 1) {
                val w = words[0]
                if (w in SHORT_DIRECT_COMMANDS) return false
                val replyTokens = replyNorm.split(' ').toSet()
                return w.length >= 4 && w in replyTokens
            }
            if (replyNorm.contains(primary)) return true
            val replyTokens = replyNorm.split(' ').filter { it.length >= 3 }.toSet()
            val sigWords = words.filter { it.length >= 3 }
            if (sigWords.size >= 2 && replyTokens.isNotEmpty()) {
                val overlap = sigWords.count { it in replyTokens }
                if (overlap.toDouble() / sigWords.size.toDouble() >= 0.65) return true
            }
            return false
        }

        private fun normalize(text: String): String = text
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9\\s']"), " ")
            .replace("'", "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
