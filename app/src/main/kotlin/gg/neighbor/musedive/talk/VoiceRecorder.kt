// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.talk

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import gg.neighbor.musedive.core.muse.MuseVoiceNote
import gg.neighbor.musedive.core.muse.VoiceEndDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** One spoken note: 16 kHz mono PCM until the speaker goes quiet, the length limit, or [finishNow]. */
class VoiceRecorder(private val context: Context) {
    class Note(val pcm: ShortArray, val heardSpeech: Boolean)
    class CapturedUtterance(
        val pcm: ShortArray,
        val duringMedia: Boolean,
        val userRequestedSend: Boolean = false,
    )

    @Volatile private var finish = false
    @Volatile private var finishContinuous = false
    @Volatile private var activeContinuousVad: gg.neighbor.musedive.tofu.ContinuousVad? = null

    fun finishNow() {
        finish = true
    }

    /** Immediately finishes the active continuous utterance and sends whatever the user has spoken so far. */
    fun finishContinuousNow() {
        finishContinuous = true
    }

    /** True while continuous listening currently has buffered user speech ready to flush on tap. */
    fun hasContinuousSpeech(): Boolean = activeContinuousVad?.hasActiveSpeech() == true

    fun permitted() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Null when the microphone could not be opened (no permission, or another app holds it). */
    @SuppressLint("MissingPermission")
    suspend fun record(): Note? = withContext(Dispatchers.IO) {
        if (!permitted()) return@withContext null
        finish = false
        val rate = MuseVoiceNote.RATE
        val block = rate / 10
        val minBuffer = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = runCatching {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, block * 2 * 4))
        }.getOrNull() ?: return@withContext null
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return@withContext null
        }
        val detector = VoiceEndDetector(rate)
        val kept = ArrayList<ShortArray>()
        var skip = rate * SKIP_MS / 1000
        var totalSamples = 0
        var manualIdleFloor: Double? = null
        var manualSpeakerRms = 0.0
        var manualDropSamples = 0
        var manualNoStrongSamples = 0
        var manualVoiceStreak = 0
        var lastSpeakerEnd = 0
        var lastStrongEnd = 0
        var trimTargetEnd: Int? = null
        try {
            recorder.startRecording()
            val buffer = ShortArray(block)
            while (currentCoroutineContext().isActive && !finish) {
                val n = recorder.read(buffer, 0, block)
                if (n <= 0) break
                var chunk = buffer.copyOf(n)
                if (skip > 0) {
                    val drop = minOf(skip, n)
                    skip -= drop
                    chunk = chunk.copyOfRange(drop, n)
                    if (chunk.isEmpty()) continue
                }
                kept += chunk
                totalSamples += chunk.size
                if (detector.feed(chunk)) break
                val rms = gg.neighbor.musedive.tofu.ContinuousVad.rms(chunk)
                if (!detector.heardSpeech) {
                    val capped = rms.coerceAtMost(350.0)
                    manualIdleFloor = manualIdleFloor?.let { it * 0.8 + capped * 0.2 } ?: capped
                    continue
                }
                // Two-tier speaker-locked endpointing matching ContinuousVad:
                // 1) 1250ms below 36% of speaker level ends cleanly after brief natural pauses.
                // 2) 2200ms below 55% of speaker level escapes background noise / other people talking.
                if (manualSpeakerRms == 0.0) {
                    manualSpeakerRms = rms
                    lastSpeakerEnd = totalSamples
                    lastStrongEnd = totalSamples
                }
                val dropThreshold = (manualSpeakerRms * 0.36).coerceIn(240.0, 1400.0)
                val strongThreshold = (manualSpeakerRms * 0.55).coerceIn(320.0, 2000.0)
                val isStrong = rms >= strongThreshold
                if (isStrong) {
                    manualNoStrongSamples = 0
                    lastStrongEnd = totalSamples
                } else if (manualSpeakerRms >= 500.0) {
                    manualNoStrongSamples += chunk.size
                    if (manualNoStrongSamples >= (rate * 22) / 10) {
                        trimTargetEnd = lastStrongEnd
                        break
                    }
                }
                if (manualSpeakerRms >= 450.0 && rms < dropThreshold) {
                    manualVoiceStreak = 0
                    manualDropSamples += chunk.size
                    if (manualDropSamples >= (rate * 125) / 100) {
                        trimTargetEnd = lastSpeakerEnd
                        break
                    }
                } else {
                    manualSpeakerRms = if (rms >= manualSpeakerRms) {
                        manualSpeakerRms * 0.82 + rms * 0.18
                    } else {
                        manualSpeakerRms * 0.90 + rms * 0.10
                    }
                    if (manualDropSamples > 0) {
                        manualVoiceStreak++
                        if (manualVoiceStreak >= 2 || isStrong) {
                            manualDropSamples = 0
                            manualVoiceStreak = 0
                            lastSpeakerEnd = totalSamples
                        }
                    } else {
                        lastSpeakerEnd = totalSamples
                    }
                }
            }
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
        val keepSamples = if (trimTargetEnd != null && trimTargetEnd > 0) {
            (trimTargetEnd + (rate * 35) / 100).coerceAtMost(totalSamples)
        } else {
            totalSamples
        }
        val pcm = ShortArray(keepSamples)
        var at = 0
        for (part in kept) {
            if (at >= keepSamples) break
            val len = minOf(part.size, keepSamples - at)
            part.copyInto(pcm, at, 0, len)
            at += len
        }
        val realSpeech = gg.neighbor.musedive.tofu.ContinuousVad.containsRealSpeech(
            pcm = pcm,
            sampleRate = rate,
            knownNoiseFloor = manualIdleFloor,
        )
        Note(pcm, realSpeech)
    }

    /**
     * Listens continuously with adaptive VAD until a real spoken utterance completes, [finishContinuousNow]
     * is called while speaking, or [shouldContinue] returns false.
     * Immediately stops and releases the microphone when paused, muted, or inside a privacy-excluded app.
     */
    @SuppressLint("MissingPermission")
    suspend fun listenContinuous(
        shouldContinue: () -> Boolean,
        onLevel: (Float) -> Unit,
        onSpeechStarted: () -> Unit,
        onSpeechCleared: () -> Unit = {},
        useEchoCancellation: Boolean = true,
        isAssistantSpeaking: () -> Boolean = { false },
        isAssistantAudioActive: () -> Boolean = isAssistantSpeaking,
        isMediaPlaying: () -> Boolean = { false },
        isChimePlaying: () -> Boolean = { false },
    ): CapturedUtterance? = withContext(Dispatchers.IO) {
        if (!permitted() || !shouldContinue()) return@withContext null
        finishContinuous = false
        val rate = MuseVoiceNote.RATE
        val block = rate / 10 // 100 ms chunks
        val minBuffer = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // Use VOICE_RECOGNITION instead of VOICE_COMMUNICATION so opening the mic while Tofu speaks
        // never triggers Samsung's VoIP/SCO audio route switch (which silences MediaPlayer/AudioTrack mid-reply).
        // Still attach hardware AcousticEchoCanceler and NoiseSuppressor when the device exposes them.
        val source = MediaRecorder.AudioSource.VOICE_RECOGNITION
        val recorder = runCatching {
            AudioRecord(
                source,
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, block * 2 * 4),
            )
        }.getOrNull() ?: return@withContext null
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return@withContext null
        }
        val aec = if (useEchoCancellation && AcousticEchoCanceler.isAvailable()) {
            runCatching { AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true } }.getOrNull()
        } else {
            null
        }
        val ns = if (NoiseSuppressor.isAvailable()) {
            runCatching { NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true } }.getOrNull()
        } else {
            null
        }
        val vad = gg.neighbor.musedive.tofu.ContinuousVad(
            sampleRate = rate,
            isAssistantSpeaking = isAssistantSpeaking,
            isMediaPlaying = isMediaPlaying,
            isChimePlaying = isChimePlaying,
            isAssistantAudioActive = isAssistantAudioActive,
        )
        activeContinuousVad = vad
        var speechNotified = false
        try {
            recorder.startRecording()
            val buffer = ShortArray(block)
            while (currentCoroutineContext().isActive && shouldContinue()) {
                val n = recorder.read(buffer, 0, block)
                if (n <= 0) break
                val chunk = buffer.copyOf(n)
                if (finishContinuous) {
                    finishContinuous = false
                    val flushed = vad.flushNow(chunk)
                    onLevel(0f)
                    if (flushed != null &&
                        gg.neighbor.musedive.tofu.ContinuousVad.containsRealSpeech(
                            pcm = flushed.pcm,
                            sampleRate = rate,
                            strictBackground = false,
                            duringMedia = false,
                            knownNoiseFloor = flushed.noiseFloor,
                        )
                    ) {
                        return@withContext CapturedUtterance(
                            pcm = flushed.pcm,
                            duringMedia = flushed.duringMedia,
                            userRequestedSend = true,
                        )
                    }
                    if (speechNotified) {
                        speechNotified = false
                        onSpeechCleared()
                    }
                    break
                }
                when (val ev = vad.feed(chunk)) {
                    is gg.neighbor.musedive.tofu.ContinuousVad.Event.Idle -> {
                        if (speechNotified) {
                            speechNotified = false
                            onSpeechCleared()
                        }
                        onLevel(ev.level)
                    }
                    is gg.neighbor.musedive.tofu.ContinuousVad.Event.SpeechActive -> {
                        onLevel(ev.level)
                        if (!speechNotified) {
                            speechNotified = true
                            onSpeechStarted()
                        }
                    }
                    is gg.neighbor.musedive.tofu.ContinuousVad.Event.UtteranceReady -> {
                        onLevel(0f)
                        val tappedSend = finishContinuous
                        if (tappedSend) finishContinuous = false
                        val duringMedia = ev.duringMedia || isMediaPlaying()
                        if (gg.neighbor.musedive.tofu.ContinuousVad.containsRealSpeech(
                                pcm = ev.pcm,
                                sampleRate = rate,
                                strictBackground = !tappedSend,
                                duringMedia = if (tappedSend) false else duringMedia,
                                knownNoiseFloor = ev.noiseFloor,
                            )
                        ) {
                            return@withContext CapturedUtterance(
                                pcm = ev.pcm,
                                duringMedia = duringMedia,
                                userRequestedSend = tappedSend,
                            )
                        }
                        if (speechNotified) {
                            speechNotified = false
                            onSpeechCleared()
                        }
                    }
                }
            }
        } finally {
            if (activeContinuousVad === vad) activeContinuousVad = null
            onLevel(0f)
            runCatching { recorder.stop() }
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            recorder.release()
        }
        null
    }

    private companion object {
        /** Drops the start tone and tap vibration from the note so they cannot trigger ASR. */
        const val SKIP_MS = 450
    }
}
