// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.tofu

import kotlin.math.sqrt

/**
 * Pure Voice Activity Detector for continuous hands-free listening and barge-in.
 * Uses adaptive ambient noise floor + RMS energy + speech-band zero-crossing rate (ZCR)
 * with a pre-speech ring buffer so first words are not clipped and silence/taps/background hum
 * are never sent as voice notes.
 *
 * When [isAssistantSpeaking] returns true (barge-in while Tofu is replying with hardware AEC),
 * it applies a stricter energy threshold and requires sustained speech before signaling
 * [Event.SpeechActive] so residual speaker bleed does not self-interrupt, then seamlessly
 * captures the rest of the user's utterance once TTS is cut off.
 */
class ContinuousVad(
    private val sampleRate: Int = 16000,
    private val isAssistantSpeaking: () -> Boolean = { false },
) {
    sealed class Event {
        data class Idle(val level: Float) : Event()
        data class SpeechActive(val level: Float) : Event()
        data class UtteranceReady(val pcm: ShortArray) : Event()
    }

    private val preRollLimit = (sampleRate * PRE_ROLL_MS / 1000).coerceAtLeast(1)
    private val minSpeechSamples = (sampleRate * MIN_SPEECH_MS / 1000).coerceAtLeast(1)
    private val bargeInConfirmSamples = (sampleRate * BARGE_IN_CONFIRM_MS / 1000).coerceAtLeast(1)
    private val endSilenceSamples = (sampleRate * END_SILENCE_MS / 1000).coerceAtLeast(1)
    private val maxUtteranceSamples = (sampleRate * MAX_UTTERANCE_MS / 1000).coerceAtLeast(1)
    private val warmupSamples = (sampleRate * WARMUP_MS / 1000).coerceAtLeast(1)
    private val bargeInWarmupSamples = (sampleRate * BARGE_IN_WARMUP_MS / 1000).coerceAtLeast(1)

    private var noiseFloor = INITIAL_NOISE_RMS
    private var seenSamples = 0
    private val preRoll = ArrayDeque<ShortArray>()
    private var preRollCount = 0

    private var inSpeech = false
    private var confirmedSpeech = false
    private var startedDuringPlayback = false
    private var bargeInNotified = false
    private var speechSamples = 0
    private var silenceSamples = 0
    private var utteranceSamples = 0
    private val captured = ArrayList<ShortArray>()

    fun reset() {
        preRoll.clear()
        preRollCount = 0
        inSpeech = false
        confirmedSpeech = false
        startedDuringPlayback = false
        bargeInNotified = false
        speechSamples = 0
        silenceSamples = 0
        utteranceSamples = 0
        captured.clear()
    }

    fun feed(chunk: ShortArray): Event {
        if (chunk.isEmpty()) return Event.Idle(0f)
        seenSamples += chunk.size
        val rms = rms(chunk)
        val zcr = zcr(chunk)
        val assistantTalking = isAssistantSpeaking()
        val level = ((rms - noiseFloor) / (MAX_LEVEL_RMS - noiseFloor).coerceAtLeast(400.0))
            .toFloat()
            .coerceIn(0f, 1f)

        val threshold = if (assistantTalking) {
            (noiseFloor * BARGE_IN_RATIO).coerceIn(BARGE_IN_MIN_RMS, BARGE_IN_MAX_RMS)
        } else {
            (noiseFloor * SPEECH_RATIO).coerceIn(MIN_SPEECH_RMS, MAX_SPEECH_RMS)
        }
        val effectiveWarmup = if (assistantTalking) bargeInWarmupSamples else warmupSamples
        val isVoiceFrame = seenSamples >= effectiveWarmup &&
            rms >= threshold &&
            zcr in MIN_SPEECH_ZCR..MAX_SPEECH_ZCR

        if (!inSpeech) {
            if (isVoiceFrame) {
                inSpeech = true
                startedDuringPlayback = assistantTalking
                bargeInNotified = !assistantTalking
                confirmedSpeech = false
                speechSamples = chunk.size
                silenceSamples = 0
                captured.clear()
                for (pre in preRoll) captured += pre
                captured += chunk.copyOf()
                utteranceSamples = preRollCount + chunk.size
                if (speechSamples >= minSpeechSamples) confirmedSpeech = true
                if (startedDuringPlayback) {
                    if (speechSamples >= bargeInConfirmSamples) {
                        bargeInNotified = true
                        return Event.SpeechActive(level)
                    }
                    // Wait for sustained voice before interrupting Tofu's reply.
                    return Event.Idle(level * 0.5f)
                }
                return Event.SpeechActive(level)
            } else {
                // Adapt noise floor smoothly from non-speech frames.
                val alpha = if (seenSamples < warmupSamples) 0.25 else if (assistantTalking) 0.12 else 0.06
                val maxFloor = if (assistantTalking) BARGE_IN_MAX_NOISE_FLOOR else MAX_NOISE_FLOOR
                noiseFloor = (noiseFloor * (1.0 - alpha) + rms * alpha).coerceIn(MIN_NOISE_FLOOR, maxFloor)
                pushPreRoll(chunk.copyOf())
                return Event.Idle(level * 0.4f)
            }
        }

        // Currently capturing a candidate utterance.
        captured += chunk.copyOf()
        utteranceSamples += chunk.size

        if (isVoiceFrame) {
            speechSamples += chunk.size
            silenceSamples = 0
            if (speechSamples >= minSpeechSamples) confirmedSpeech = true
            if (startedDuringPlayback && !bargeInNotified && speechSamples >= bargeInConfirmSamples) {
                bargeInNotified = true
            }
        } else {
            silenceSamples += chunk.size
        }

        // If a brief residual echo spike happened during playback and dropped before confirming barge-in, reset cleanly.
        if (startedDuringPlayback && !bargeInNotified && silenceSamples >= BARGE_IN_DROP_SILENCE_MS * sampleRate / 1000) {
            reset()
            return Event.Idle(0f)
        }

        val hitSilence = silenceSamples >= endSilenceSamples
        val hitMax = utteranceSamples >= maxUtteranceSamples
        if (hitSilence || hitMax) {
            if (!confirmedSpeech || (startedDuringPlayback && !bargeInNotified)) {
                // Short tap, knock, or brief noise burst: drop silently.
                reset()
                return Event.Idle(0f)
            }
            val pcm = ShortArray(utteranceSamples)
            var pos = 0
            for (part in captured) {
                part.copyInto(pcm, pos)
                pos += part.size
            }
            reset()
            return Event.UtteranceReady(pcm)
        }
        return if (bargeInNotified) Event.SpeechActive(level) else Event.Idle(level * 0.5f)
    }

    private fun pushPreRoll(chunk: ShortArray) {
        preRoll.addLast(chunk)
        preRollCount += chunk.size
        while (preRollCount > preRollLimit && preRoll.size > 1) {
            preRollCount -= preRoll.removeFirst().size
        }
    }

    companion object {
        private const val INITIAL_NOISE_RMS = 180.0
        private const val MIN_NOISE_FLOOR = 80.0
        private const val MAX_NOISE_FLOOR = 900.0
        private const val BARGE_IN_MAX_NOISE_FLOOR = 1400.0
        private const val MIN_SPEECH_RMS = 380.0
        private const val MAX_SPEECH_RMS = 1800.0
        private const val BARGE_IN_MIN_RMS = 1150.0
        private const val BARGE_IN_MAX_RMS = 3000.0
        private const val MAX_LEVEL_RMS = 3500.0
        private const val SPEECH_RATIO = 2.6
        private const val BARGE_IN_RATIO = 3.6
        private const val MIN_SPEECH_ZCR = 0.015
        private const val MAX_SPEECH_ZCR = 0.36
        private const val WARMUP_MS = 250
        private const val BARGE_IN_WARMUP_MS = 450
        private const val PRE_ROLL_MS = 500
        private const val MIN_SPEECH_MS = 350
        private const val BARGE_IN_CONFIRM_MS = 320
        private const val BARGE_IN_DROP_SILENCE_MS = 220
        private const val END_SILENCE_MS = 1100
        private const val MAX_UTTERANCE_MS = 18_000

        fun rms(samples: ShortArray): Double {
            if (samples.isEmpty()) return 0.0
            var sum = 0.0
            for (s in samples) {
                val d = s.toDouble()
                sum += d * d
            }
            return sqrt(sum / samples.size)
        }

        fun zcr(samples: ShortArray): Double {
            if (samples.size < 2) return 0.0
            var crossings = 0
            var prev = samples[0] >= 0
            for (i in 1 until samples.size) {
                val cur = samples[i] >= 0
                if (cur != prev) {
                    crossings++
                    prev = cur
                }
            }
            return crossings.toDouble() / (samples.size - 1)
        }

        /**
         * Verifies a captured 16-bit PCM clip actually contains sustained human speech
         * rather than silence, tap thuds, chime bleed, or steady background hum (which cause ASR
         * to hallucinate filler phrases like "Thank you.").
         */
        fun containsRealSpeech(pcm: ShortArray, sampleRate: Int = 16000): Boolean {
            val frameSize = (sampleRate / 10).coerceAtLeast(160) // 100 ms frames
            if (pcm.size < frameSize * 3) return false
            val frameCount = pcm.size / frameSize
            val frameRms = DoubleArray(frameCount)
            val frameZcr = DoubleArray(frameCount)
            val slice = ShortArray(frameSize)
            for (i in 0 until frameCount) {
                pcm.copyInto(slice, 0, i * frameSize, (i + 1) * frameSize)
                frameRms[i] = rms(slice)
                frameZcr[i] = zcr(slice)
            }
            val sortedRms = frameRms.copyOf().apply { sort() }
            val baseline = sortedRms[(frameCount * 2) / 10].coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
            val threshold = (baseline * 2.5).coerceIn(420.0, 1800.0)

            var voiceFrames = 0
            var peakRms = 0.0
            for (i in 0 until frameCount) {
                val r = frameRms[i]
                if (r > peakRms) peakRms = r
                if (r >= threshold && frameZcr[i] in MIN_SPEECH_ZCR..MAX_SPEECH_ZCR) {
                    voiceFrames++
                }
            }
            return voiceFrames >= 3 && peakRms >= 650.0
        }
    }
}
