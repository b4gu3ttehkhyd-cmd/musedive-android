// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.tofu

import kotlin.math.sqrt

/**
 * Pure Voice Activity Detector for continuous hands-free listening and barge-in.
 * Uses adaptive ambient noise floor + RMS energy + speech-band zero-crossing rate (ZCR)
 * with a short pre-speech ring buffer so first words are not clipped while silence, taps,
 * chimes, reel/video audio, and distant background voices are ignored.
 *
 * When [isAssistantSpeaking] or [isMediaPlaying] returns true, it applies stricter near-field
 * energy thresholds and requires sustained speech confirmation before signaling [Event.SpeechActive]
 * so speaker bleed or reel/video audio does not trigger false sends or self-interruptions.
 */
class ContinuousVad(
    private val sampleRate: Int = 16000,
    private val isAssistantSpeaking: () -> Boolean = { false },
    private val isMediaPlaying: () -> Boolean = { false },
    private val isChimePlaying: () -> Boolean = { false },
    private val isAssistantAudioActive: () -> Boolean = isAssistantSpeaking,
) {
    sealed class Event {
        data class Idle(val level: Float) : Event()
        data class SpeechActive(val level: Float) : Event()
        data class UtteranceReady(
            val pcm: ShortArray,
            val duringMedia: Boolean = false,
            val noiseFloor: Double = INITIAL_NOISE_RMS,
        ) : Event()
    }

    private val preRollLimit = (sampleRate * PRE_ROLL_MS / 1000).coerceAtLeast(1)
    private val minSpeechSamples = (sampleRate * MIN_SPEECH_MS / 1000).coerceAtLeast(1)
    private val minFlushSpeechSamples = (sampleRate * MIN_FLUSH_SPEECH_MS / 1000).coerceAtLeast(1)
    private val bargeInConfirmSamples = (sampleRate * BARGE_IN_CONFIRM_MS / 1000).coerceAtLeast(1)
    private val mediaConfirmSamples = (sampleRate * MEDIA_CONFIRM_MS / 1000).coerceAtLeast(1)
    private val endSilenceSamples = (sampleRate * END_SILENCE_MS / 1000).coerceAtLeast(1)
    private val noSpeakerSamplesLimit = (sampleRate * NO_SPEAKER_TIMEOUT_MS / 1000).coerceAtLeast(1)
    private val maxUtteranceSamples = (sampleRate * MAX_UTTERANCE_MS / 1000).coerceAtLeast(1)
    private val warmupSamples = (sampleRate * WARMUP_MS / 1000).coerceAtLeast(1)
    private val bargeInWarmupSamples = (sampleRate * BARGE_IN_WARMUP_MS / 1000).coerceAtLeast(1)

    private var noiseFloor = INITIAL_NOISE_RMS
    private var assistantEchoFloor = INITIAL_ASSISTANT_ECHO_RMS
    private var seenSamples = 0
    private var lastAssistantAudioActive = false
    private var aecSettleRemaining = 0
    private val preRoll = ArrayDeque<ShortArray>()
    private var preRollCount = 0

    private var inSpeech = false
    private var confirmedSpeech = false
    private var startedDuringProtectedAudio = false
    private var utteranceSawMedia = false
    private var protectedConfirmSamples = bargeInConfirmSamples
    private var speechNotified = false
    private var speechSamples = 0
    private var silenceSamples = 0
    private var sinceStrongVoiceSamples = 0
    private var trailingVoiceStreak = 0
    private var speakerRms = 0.0
    private var lastVoiceSampleEnd = 0
    private var lastStrongVoiceEnd = 0
    private var utteranceSamples = 0
    private val captured = ArrayList<ShortArray>()

    fun hasActiveSpeech(): Boolean = inSpeech && speechSamples >= minFlushSpeechSamples

    /**
     * Immediately finalizes and returns any captured speech when the user taps Tofu to send now.
     * Optionally appends [extraChunk] (the just-read mic frame) before flushing so tap-to-send never races with reset.
     * Returns null if no real speech has been captured yet (so tapping while idle never sends silence/filler).
     */
    fun flushNow(extraChunk: ShortArray? = null): Event.UtteranceReady? {
        if (!inSpeech || captured.isEmpty() || speechSamples < minFlushSpeechSamples) {
            reset()
            return null
        }
        if (extraChunk != null && extraChunk.isNotEmpty()) {
            captured += extraChunk.copyOf()
            utteranceSamples += extraChunk.size
        }
        val pcm = assembleCaptured(trimToEnd = null)
        val hadMedia = utteranceSawMedia
        val floor = noiseFloor
        reset()
        return Event.UtteranceReady(pcm, duringMedia = hadMedia, noiseFloor = floor)
    }

    fun reset() {
        preRoll.clear()
        preRollCount = 0
        inSpeech = false
        confirmedSpeech = false
        startedDuringProtectedAudio = false
        utteranceSawMedia = false
        protectedConfirmSamples = bargeInConfirmSamples
        speechNotified = false
        speechSamples = 0
        silenceSamples = 0
        sinceStrongVoiceSamples = 0
        trailingVoiceStreak = 0
        speakerRms = 0.0
        lastVoiceSampleEnd = 0
        lastStrongVoiceEnd = 0
        utteranceSamples = 0
        captured.clear()
    }

    fun feed(chunk: ShortArray): Event {
        if (chunk.isEmpty()) return Event.Idle(0f)
        seenSamples += chunk.size
        val rms = rms(chunk)
        val zcr = zcr(chunk)
        val assistantTalking = isAssistantSpeaking()
        val assistantAudioNow = isAssistantAudioActive()
        val mediaPlaying = isMediaPlaying()
        val chimeActive = isChimePlaying()
        val protectedAudio = assistantTalking || mediaPlaying

        // Whenever a new TTS sentence begins playing, re-arm a brief AEC settle hold so speaker onset doesn't self-interrupt.
        if (assistantAudioNow && !lastAssistantAudioActive) {
            aecSettleRemaining = bargeInWarmupSamples
        }
        lastAssistantAudioActive = assistantAudioNow
        if (aecSettleRemaining > 0) {
            aecSettleRemaining = (aecSettleRemaining - chunk.size).coerceAtLeast(0)
        }

        if (chimeActive && !inSpeech) {
            preRoll.clear()
            preRollCount = 0
            return Event.Idle(0f)
        }

        // Track actual speaker-to-mic bleed level during assistant playback (without the low 1600 clamp),
        // so loud tablet speakers adapt the barge-in floor cleanly instead of self-interrupting Tofu.
        if (assistantTalking && assistantAudioNow && !inSpeech) {
            val echoAlpha = if (rms > assistantEchoFloor) 0.35 else 0.05
            assistantEchoFloor = (assistantEchoFloor * (1.0 - echoAlpha) + rms * echoAlpha)
                .coerceIn(INITIAL_ASSISTANT_ECHO_RMS, MAX_ASSISTANT_ECHO_FLOOR)
        }

        val level = ((rms - noiseFloor) / (MAX_LEVEL_RMS - noiseFloor).coerceAtLeast(400.0))
            .toFloat()
            .coerceIn(0f, 1f)

        val threshold = when {
            assistantTalking -> maxOf(
                (noiseFloor * BARGE_IN_RATIO).coerceIn(BARGE_IN_MIN_RMS, BARGE_IN_MAX_RMS),
                (assistantEchoFloor * BARGE_IN_ECHO_RATIO).coerceIn(BARGE_IN_MIN_RMS, BARGE_IN_MAX_RMS),
            )
            mediaPlaying -> (noiseFloor * MEDIA_RATIO).coerceIn(MEDIA_MIN_RMS, MEDIA_MAX_RMS)
            else -> (noiseFloor * SPEECH_RATIO).coerceIn(MIN_SPEECH_RMS, MAX_SPEECH_RMS)
        }
        val effectiveWarmup = if (assistantTalking) bargeInWarmupSamples else warmupSamples
        val inAecSettle = assistantTalking && aecSettleRemaining > 0
        val isVoiceFrame = !chimeActive &&
            !inAecSettle &&
            seenSamples >= effectiveWarmup &&
            rms >= threshold &&
            zcr in MIN_SPEECH_ZCR..MAX_SPEECH_ZCR

        if (!inSpeech) {
            if (isVoiceFrame) {
                inSpeech = true
                startedDuringProtectedAudio = protectedAudio
                utteranceSawMedia = mediaPlaying
                protectedConfirmSamples = if (assistantTalking) bargeInConfirmSamples else mediaConfirmSamples
                speechNotified = !protectedAudio
                confirmedSpeech = false
                speechSamples = chunk.size
                silenceSamples = 0
                sinceStrongVoiceSamples = 0
                trailingVoiceStreak = 0
                speakerRms = rms
                captured.clear()
                for (pre in preRoll) captured += pre
                captured += chunk.copyOf()
                utteranceSamples = preRollCount + chunk.size
                lastVoiceSampleEnd = utteranceSamples
                lastStrongVoiceEnd = utteranceSamples
                if (speechSamples >= minSpeechSamples) confirmedSpeech = true
                if (startedDuringProtectedAudio) {
                    if (speechSamples >= protectedConfirmSamples) {
                        speechNotified = true
                        return Event.SpeechActive(level)
                    }
                    // Wait for sustained near-field voice before interrupting Tofu or accepting speech over media.
                    return Event.Idle(level * 0.5f)
                }
                return Event.SpeechActive(level)
            } else {
                // During inter-sentence synthesis silence (assistantTalking && !assistantAudioNow), freeze noiseFloor
                // so it cannot decay to room quiet right before the next TTS sentence starts playing.
                if (!assistantTalking || assistantAudioNow) {
                    val alpha = when {
                        seenSamples < warmupSamples -> 0.20
                        protectedAudio -> 0.14
                        else -> 0.08
                    }
                    // Cap noise-floor learning during warmup so speaking right as the mic opens never
                    // poisons noiseFloor and locks out the rest of the user's sentence.
                    val maxFloor = when {
                        protectedAudio -> PROTECTED_MAX_NOISE_FLOOR
                        seenSamples < warmupSamples -> WARMUP_MAX_NOISE_FLOOR
                        else -> MAX_NOISE_FLOOR
                    }
                    val sampleRms = if (!protectedAudio && seenSamples < warmupSamples) {
                        rms.coerceAtMost(WARMUP_MAX_NOISE_FLOOR)
                    } else {
                        rms
                    }
                    noiseFloor = (noiseFloor * (1.0 - alpha) + sampleRms * alpha).coerceIn(MIN_NOISE_FLOOR, maxFloor)
                }
                // Never stash mic warmup frames in pre-roll so past/startup audio cannot leak into the clip.
                if (seenSamples >= effectiveWarmup && !inAecSettle) {
                    pushPreRoll(chunk.copyOf())
                }
                return Event.Idle(level * 0.4f)
            }
        }

        // Currently capturing a candidate utterance.
        if (mediaPlaying) utteranceSawMedia = true
        captured += chunk.copyOf()
        utteranceSamples += chunk.size

        // Two-tier speaker-locked endpointing:
        // 1. continueThreshold (36% of smoothed speakerRms, max 1400) keeps normal unstressed syllables &
        //    softer words alive while filtering distant noise; 1250ms below it ends cleanly on quiet pauses.
        // 2. strongSpeakerThreshold (55% of smoothed speakerRms, max 2200) detects when near-field speech
        //    has truly stopped even if louder background chatter/other people stay above continueThreshold;
        //    2200ms without near-field speaker energy ends and trims back to the user's last strong word.
        val continueThreshold = if (confirmedSpeech) {
            maxOf(threshold, (speakerRms * SPEAKER_CONTINUE_RATIO).coerceAtMost(MAX_CONTINUE_RMS))
        } else {
            threshold
        }
        val strongSpeakerThreshold = maxOf(
            threshold * 1.20,
            (speakerRms * SPEAKER_STRONG_RATIO).coerceAtMost(MAX_STRONG_SPEAKER_RMS),
        )
        val isContinuingVoice = isVoiceFrame && rms >= continueThreshold
        val isStrongSpeakerVoice = isVoiceFrame && rms >= strongSpeakerThreshold

        if (isStrongSpeakerVoice) {
            sinceStrongVoiceSamples = 0
            lastStrongVoiceEnd = utteranceSamples
        } else if (confirmedSpeech) {
            sinceStrongVoiceSamples += chunk.size
        }

        if (isContinuingVoice) {
            // Smoothly track typical speaking level (avoid letting a single loud plosive spike ratchet it too high).
            speakerRms = if (rms >= speakerRms) {
                speakerRms * 0.82 + rms * 0.18
            } else {
                speakerRms * 0.90 + rms * 0.10
            }
            speechSamples += chunk.size
            if (speechSamples >= minSpeechSamples) confirmedSpeech = true
            if (startedDuringProtectedAudio && !speechNotified && speechSamples >= protectedConfirmSamples) {
                speechNotified = true
            }
            if (confirmedSpeech && silenceSamples > 0) {
                // Require 2 consecutive voice frames or clearly strong voice to reset trailing silence,
                // holding silenceSamples steady on frame 1 so resuming speech never triggers hitSilence on frame 1.
                trailingVoiceStreak++
                if (trailingVoiceStreak >= 2 || isStrongSpeakerVoice) {
                    silenceSamples = 0
                    trailingVoiceStreak = 0
                    lastVoiceSampleEnd = utteranceSamples
                }
            } else {
                silenceSamples = 0
                trailingVoiceStreak = 0
                lastVoiceSampleEnd = utteranceSamples
            }
        } else {
            trailingVoiceStreak = 0
            silenceSamples += chunk.size
        }

        // If a brief residual echo or media spike dropped before confirming sustained voice, reset cleanly.
        if (startedDuringProtectedAudio && !speechNotified && silenceSamples >= PROTECTED_DROP_SILENCE_MS * sampleRate / 1000) {
            reset()
            return Event.Idle(0f)
        }

        val hitSilence = silenceSamples >= endSilenceSamples
        val hitNoSpeaker = confirmedSpeech && sinceStrongVoiceSamples >= noSpeakerSamplesLimit
        val hitMax = utteranceSamples >= maxUtteranceSamples
        if (hitSilence || hitNoSpeaker || hitMax) {
            if (!confirmedSpeech || (startedDuringProtectedAudio && !speechNotified)) {
                // Short tap, knock, or brief noise/media burst: drop silently.
                reset()
                return Event.Idle(0f)
            }
            val trimEnd = when {
                hitNoSpeaker && !hitSilence -> lastStrongVoiceEnd
                hitSilence -> lastVoiceSampleEnd
                else -> null
            }
            val pcm = assembleCaptured(trimToEnd = trimEnd)
            val hadMedia = utteranceSawMedia
            val floor = noiseFloor
            reset()
            return Event.UtteranceReady(pcm, duringMedia = hadMedia, noiseFloor = floor)
        }
        return if (speechNotified) Event.SpeechActive(level) else Event.Idle(level * 0.5f)
    }

    private fun assembleCaptured(trimToEnd: Int?): ShortArray {
        val tailPad = (sampleRate * TRAILING_PAD_MS / 1000).coerceAtLeast(1)
        val keepSamples = if (trimToEnd != null && trimToEnd > 0) {
            (trimToEnd + tailPad).coerceAtMost(utteranceSamples)
        } else {
            utteranceSamples
        }
        val pcm = ShortArray(keepSamples)
        var pos = 0
        for (part in captured) {
            if (pos >= keepSamples) break
            val copyLen = minOf(part.size, keepSamples - pos)
            part.copyInto(pcm, pos, 0, copyLen)
            pos += copyLen
        }
        return pcm
    }

    private fun pushPreRoll(chunk: ShortArray) {
        preRoll.addLast(chunk)
        preRollCount += chunk.size
        while (preRollCount > preRollLimit && preRoll.size > 1) {
            preRollCount -= preRoll.removeFirst().size
        }
    }

    companion object {
        private const val INITIAL_NOISE_RMS = 160.0
        private const val INITIAL_ASSISTANT_ECHO_RMS = 900.0
        private const val MIN_NOISE_FLOOR = 70.0
        private const val WARMUP_MAX_NOISE_FLOOR = 280.0
        private const val MAX_NOISE_FLOOR = 850.0
        private const val PROTECTED_MAX_NOISE_FLOOR = 1600.0
        private const val MAX_ASSISTANT_ECHO_FLOOR = 12_000.0
        private const val MIN_SPEECH_RMS = 320.0
        private const val MAX_SPEECH_RMS = 1600.0
        private const val SPEAKER_CONTINUE_RATIO = 0.36
        private const val MAX_CONTINUE_RMS = 1400.0
        private const val SPEAKER_STRONG_RATIO = 0.55
        private const val MAX_STRONG_SPEAKER_RMS = 2200.0
        private const val MEDIA_MIN_RMS = 700.0
        private const val MEDIA_MAX_RMS = 2200.0
        private const val BARGE_IN_MIN_RMS = 2200.0
        private const val BARGE_IN_MAX_RMS = 18_000.0
        private const val MAX_LEVEL_RMS = 3500.0
        private const val SPEECH_RATIO = 2.4
        private const val MEDIA_RATIO = 2.9
        private const val BARGE_IN_RATIO = 4.0
        private const val BARGE_IN_ECHO_RATIO = 2.4
        private const val MIN_SPEECH_ZCR = 0.015
        private const val MAX_SPEECH_ZCR = 0.38
        private const val WARMUP_MS = 150
        private const val BARGE_IN_WARMUP_MS = 450
        private const val PRE_ROLL_MS = 300
        private const val TRAILING_PAD_MS = 350
        private const val MIN_SPEECH_MS = 250
        private const val MIN_FLUSH_SPEECH_MS = 150
        private const val MEDIA_CONFIRM_MS = 300
        private const val BARGE_IN_CONFIRM_MS = 400
        private const val PROTECTED_DROP_SILENCE_MS = 220
        private const val END_SILENCE_MS = 1250
        private const val NO_SPEAKER_TIMEOUT_MS = 2200
        private const val MAX_UTTERANCE_MS = 12_000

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
         * Verifies a captured 16-bit PCM clip actually contains sustained near-field human speech
         * rather than silence, tap thuds, chime bleed, media bleed, or distant background chatter.
         * Uses [knownNoiseFloor] (when provided) + the quietest frames so long trimmed utterances
         * never mistake the speaker's own voice for the noise floor.
         */
        fun containsRealSpeech(
            pcm: ShortArray,
            sampleRate: Int = 16000,
            strictBackground: Boolean = false,
            duringMedia: Boolean = false,
            knownNoiseFloor: Double? = null,
        ): Boolean {
            val frameSize = (sampleRate / 10).coerceAtLeast(160) // 100 ms frames
            if (pcm.size < frameSize * 2) return false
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
            val maxFloor = if (duringMedia) PROTECTED_MAX_NOISE_FLOOR else MAX_NOISE_FLOOR
            // Use at most the 3rd quietest frame (not 20% of a trimmed clip!) and combine with knownNoiseFloor
            // so multi-second speech with short pre/post padding never computes an inflated baseline.
            val quietIdx = minOf((frameCount / 10), 2).coerceIn(0, frameCount - 1)
            val clipBaseline = sortedRms[quietIdx]
            val rawBaseline = if (knownNoiseFloor != null) minOf(knownNoiseFloor, clipBaseline) else clipBaseline
            val baseline = rawBaseline.coerceIn(MIN_NOISE_FLOOR, maxFloor)

            val ratio = when {
                duringMedia -> 2.7
                strictBackground -> 2.1
                else -> 1.9
            }
            val minThresh = when {
                duringMedia -> 640.0
                strictBackground -> 320.0
                else -> 260.0
            }
            val maxThresh = if (duringMedia) 2200.0 else 1400.0
            val threshold = (baseline * ratio).coerceIn(minThresh, maxThresh)

            var voiceFrames = 0
            var consecutive = 0
            var maxConsecutive = 0
            var peakRms = 0.0
            for (i in 0 until frameCount) {
                val r = frameRms[i]
                if (r > peakRms) peakRms = r
                if (r >= threshold && frameZcr[i] in MIN_SPEECH_ZCR..MAX_SPEECH_ZCR) {
                    voiceFrames++
                    consecutive++
                    if (consecutive > maxConsecutive) maxConsecutive = consecutive
                } else {
                    consecutive = 0
                }
            }

            val minFrames = if (duringMedia) 3 else 2
            val minConsecutive = when {
                duringMedia -> 2
                strictBackground -> 2
                else -> 1
            }
            val minPeak = when {
                duringMedia -> 880.0
                strictBackground -> 460.0
                else -> 320.0
            }
            val minPeakRatio = when {
                duringMedia -> 2.5
                strictBackground -> 2.0
                else -> 1.8
            }
            return voiceFrames >= minFrames &&
                maxConsecutive >= minConsecutive &&
                peakRms >= minPeak &&
                (peakRms / baseline.coerceAtLeast(1.0)) >= minPeakRatio
        }
    }
}
