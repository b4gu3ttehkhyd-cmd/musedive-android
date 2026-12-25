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

    @Volatile private var finish = false

    fun finishNow() {
        finish = true
    }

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
                if (detector.feed(chunk)) break
            }
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
        val pcm = ShortArray(kept.sumOf { it.size })
        var at = 0
        kept.forEach { it.copyInto(pcm, at); at += it.size }
        val realSpeech = gg.neighbor.musedive.tofu.ContinuousVad.containsRealSpeech(pcm, rate)
        Note(pcm, realSpeech)
    }

    /**
     * Listens continuously with adaptive VAD until a real spoken utterance completes or [shouldContinue] returns false.
     * Immediately stops and releases the microphone when paused, muted, or inside a privacy-excluded app.
     * When [useEchoCancellation] is true, uses VOICE_COMMUNICATION + AcousticEchoCanceler + NoiseSuppressor
     * so Tofu's own TTS reply does not self-trigger barge-in.
     */
    @SuppressLint("MissingPermission")
    suspend fun listenContinuous(
        shouldContinue: () -> Boolean,
        onLevel: (Float) -> Unit,
        onSpeechStarted: () -> Unit,
        useEchoCancellation: Boolean = false,
        isAssistantSpeaking: () -> Boolean = { false },
    ): ShortArray? = withContext(Dispatchers.IO) {
        if (!permitted() || !shouldContinue()) return@withContext null
        val rate = MuseVoiceNote.RATE
        val block = rate / 10 // 100 ms chunks
        val minBuffer = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val source = if (useEchoCancellation) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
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
        val ns = if (useEchoCancellation && NoiseSuppressor.isAvailable()) {
            runCatching { NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true } }.getOrNull()
        } else {
            null
        }
        val vad = gg.neighbor.musedive.tofu.ContinuousVad(rate, isAssistantSpeaking)
        var speechNotified = false
        try {
            recorder.startRecording()
            val buffer = ShortArray(block)
            while (currentCoroutineContext().isActive && shouldContinue()) {
                val n = recorder.read(buffer, 0, block)
                if (n <= 0) break
                val chunk = buffer.copyOf(n)
                when (val ev = vad.feed(chunk)) {
                    is gg.neighbor.musedive.tofu.ContinuousVad.Event.Idle -> {
                        speechNotified = false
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
                        if (gg.neighbor.musedive.tofu.ContinuousVad.containsRealSpeech(ev.pcm, rate)) {
                            return@withContext ev.pcm
                        }
                        speechNotified = false
                    }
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

    private companion object {
        /** Drops the start tone and tap vibration from the note so they cannot trigger ASR. */
        const val SKIP_MS = 450
    }
}
