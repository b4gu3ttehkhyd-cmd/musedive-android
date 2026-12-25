// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.talk

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import gg.neighbor.musedive.AppPrefs
import gg.neighbor.musedive.core.cue.FinishNotice
import gg.neighbor.musedive.museDive
import gg.neighbor.musedive.tofu.CustomVoiceKind
import gg.neighbor.musedive.tofu.PiperVitsEngine
import gg.neighbor.musedive.tofu.SupertonicDownloader
import gg.neighbor.musedive.tofu.SupertonicEngine
import gg.neighbor.musedive.tofu.SynthesizedAudio
import gg.neighbor.musedive.tofu.VoicePackStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Speaks Tofu's full replies sentence-by-sentence in a serialized queue using:
 * 1. Jeffrey's imported custom voice pack (Supertonic style, Piper/VITS ONNX, or Reference WAV pack), or
 * 2. Built-in open-weight Supertonic-2 on-device neural young female English voice (F1/F2/F3, 44.1 kHz), with
 * 3. Tuned female Android system text-to-speech as automatic per-chunk fallback when offline/not downloaded or on failure.
 */
class ReplySpeaker(private val context: Context) {
    private val ready = CompletableDeferred<Boolean>()
    private val pending = AtomicInteger(0)
    private val generation = AtomicInteger(0)
    private val speakMutex = Mutex()
    private val ttsWaiters = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    private val _speaking = MutableStateFlow(false)
    /** True from the moment a reply is queued (including synthesis) until all queued sentences finish playing. */
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private val _playingAudio = MutableStateFlow(false)
    /** True only while AudioTrack or system TTS is actively outputting audio (used to time AEC barge-in). */
    val playingAudio: StateFlow<Boolean> = _playingAudio.asStateFlow()

    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
        .build()

    @Volatile private var activeTrack: AudioTrack? = null
    private var supertonic: SupertonicEngine? = null
    private var customSupertonic: Pair<String, SupertonicEngine>? = null
    private var customPiper: Pair<String, PiperVitsEngine>? = null
    private var preferredFemaleVoice: Voice? = null

    private val tts: TextToSpeech = TextToSpeech(context) { status ->
        val ok = status == TextToSpeech.SUCCESS
        if (ok) preferredFemaleVoice = pickNaturalFemaleEnglishVoice(tts)
        ready.complete(ok)
    }.apply {
        setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = completeUtterance(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = completeUtterance(utteranceId)
            override fun onStop(utteranceId: String?, interrupted: Boolean) = completeUtterance(utteranceId)
        })
    }

    private fun completeUtterance(utteranceId: String?) {
        if (utteranceId != null) ttsWaiters.remove(utteranceId)?.complete(Unit)
    }

    fun currentGeneration(): Int = generation.get()

    /** Cuts off any active TTS playback immediately and discards all queued/in-flight chunks from prior turns. */
    fun interrupt(): Int {
        val next = generation.incrementAndGet()
        val track = activeTrack
        activeTrack = null
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.stop() }
        runCatching { tts.stop() }
        val keys = ttsWaiters.keys.toList()
        for (k in keys) ttsWaiters.remove(k)?.complete(Unit)
        pending.set(0)
        idle()
        return next
    }

    /**
     * Synchronously registers [reply] in the speech queue so [speaking] becomes true immediately
     * (preventing premature turn completion while synthesis runs), then plays every sentence in order.
     */
    fun enqueue(scope: CoroutineScope, reply: String, expectedGen: Int) {
        val text = FinishNotice.speakable(reply).trim()
        if (text.isEmpty() || generation.get() != expectedGen) return
        beginQueuedItem()
        scope.launch {
            try {
                speakSerialized(text, expectedGen)
            } finally {
                finishQueuedItem(expectedGen)
            }
        }
    }

    suspend fun speak(reply: String, expectedGen: Int = generation.get()) {
        val text = FinishNotice.speakable(reply).trim()
        if (text.isEmpty() || generation.get() != expectedGen) return
        beginQueuedItem()
        try {
            speakSerialized(text, expectedGen)
        } finally {
            finishQueuedItem(expectedGen)
        }
    }

    /** Suspends until every queued reply for [expectedGen] has played to completion, or until interrupted. */
    suspend fun awaitIdle(expectedGen: Int) {
        _speaking.first { !it || generation.get() != expectedGen }
    }

    /** Plays a short cheerful sample with the current voice, speed, and pitch settings (used in Details). */
    suspend fun testPlay() {
        val gen = interrupt()
        speak("Hi Jeffrey! I'm Tofu, ready whenever you need me.", gen)
    }

    private fun beginQueuedItem() {
        if (pending.getAndIncrement() == 0) {
            _speaking.value = true
            audio.requestAudioFocus(focus)
        }
    }

    private fun finishQueuedItem(expectedGen: Int) {
        if (generation.get() != expectedGen) return
        if (pending.decrementAndGet() <= 0) {
            pending.set(0)
            idle()
        }
    }

    private suspend fun speakSerialized(fullText: String, expectedGen: Int) {
        speakMutex.withLock {
            if (generation.get() != expectedGen) return
            val prefs = context.museDive.prefs
            val mode = prefs.voiceMode.value
            val preset = prefs.voicePreset.value
            val speed = prefs.voiceSpeed.value.coerceIn(AppPrefs.MIN_SPEED, AppPrefs.MAX_SPEED)
            val pitch = prefs.voicePitch.value.coerceIn(AppPrefs.MIN_PITCH, AppPrefs.MAX_PITCH)

            // For on-device neural voices, synthesize one sentence at a time (<= 140 chars) so
            // Supertonic-2 never drops or skips later sentences in multi-sentence replies.
            val chunks = if (mode != AppPrefs.VOICE_SYSTEM) {
                SupertonicEngine.splitSentencesForSpeech(fullText, MAX_NEURAL_SENTENCE_CHARS)
            } else {
                SupertonicEngine.chunkText(fullText, MAX_CHUNK_CHARS)
            }
            val neuralSpeed = speed.coerceIn(SupertonicEngine.NEURAL_MIN_SPEED, SupertonicEngine.NEURAL_MAX_SPEED)
            val extraPlaybackSpeed = (speed / neuralSpeed).coerceIn(0.70f, 1.40f)

            for (chunk in chunks) {
                if (generation.get() != expectedGen) return
                val isJapanese = JAPANESE.containsMatchIn(chunk)
                var playedNeural = false
                if (mode != AppPrefs.VOICE_SYSTEM && !isJapanese) {
                    val neural = withContext(Dispatchers.Default) {
                        if (generation.get() != expectedGen) return@withContext null
                        synthesizeOnDevice(chunk, mode, preset, neuralSpeed)
                    }
                    if (generation.get() != expectedGen) return
                    if (neural != null && neural.first.pcm16.isNotEmpty()) {
                        playPcm(neural.first, pitch, extraPlaybackSpeed, neural.second, expectedGen)
                        playedNeural = true
                    }
                }
                if (!playedNeural && generation.get() == expectedGen) {
                    speakSystemChunkAndWait(chunk, isJapanese, speed, pitch, expectedGen)
                }
            }
        }
    }

    private fun synthesizeOnDevice(
        text: String,
        mode: String,
        preset: String,
        speed: Float,
    ): Pair<SynthesizedAudio, String>? {
        if (mode == AppPrefs.VOICE_CUSTOM) {
            val meta = VoicePackStore.loadMeta(context)
            if (meta != null) {
                val customDir = VoicePackStore.customDir(context)
                when (meta.kind) {
                    CustomVoiceKind.PIPER_ONNX -> {
                        val onnx = meta.modelFile?.let { File(customDir, it) }
                        val cfg = meta.configFile?.let { File(customDir, it) }
                        if (onnx != null && cfg != null && onnx.isFile && cfg.isFile) {
                            val key = "${onnx.absolutePath}:${onnx.lastModified()}"
                            val engine = customPiper?.takeIf { it.first == key }?.second ?: run {
                                customPiper?.second?.close()
                                PiperVitsEngine(onnx, cfg).also { customPiper = key to it }
                            }
                            runCatching { engine.synthesize(text, speed) }.getOrNull()
                                ?.let { return it to "Custom ONNX (${meta.name})" }
                        }
                    }
                    CustomVoiceKind.SUPERTONIC_STYLE -> {
                        val style = meta.styleFile?.let { File(customDir, it) }
                        if (style != null && style.isFile) {
                            val engine = if (meta.hasBundledSupertonic) {
                                val key = "${customDir.absolutePath}:${style.lastModified()}"
                                customSupertonic?.takeIf { it.first == key }?.second ?: run {
                                    customSupertonic?.second?.close()
                                    SupertonicEngine(customDir).also { customSupertonic = key to it }
                                }
                            } else {
                                builtInSupertonic()
                            }
                            if (engine.isReady()) {
                                runCatching { engine.synthesize(text, style, speed) }.getOrNull()
                                    ?.let { return it to "Custom style (${meta.name})" }
                            }
                        }
                    }
                    CustomVoiceKind.REFERENCE_PACK -> {
                        val normalized = text.trim().lowercase().trimEnd('.', '!', '?')
                        val matchPath = meta.phrases[normalized]
                        if (matchPath != null) {
                            decodeWavPcm16(File(customDir, matchPath))?.let {
                                return it to "Custom clip (${meta.name})"
                            }
                        }
                        val engine = builtInSupertonic()
                        val style = SupertonicDownloader.styleFile(context, preset)
                        if (engine.isReady() && style.isFile) {
                            runCatching { engine.synthesize(text, style, speed) }.getOrNull()
                                ?.let { return it to "Reference-tuned neural (${meta.name})" }
                        }
                    }
                }
            }
        }

        val engine = builtInSupertonic()
        val style = SupertonicDownloader.styleFile(context, preset)
        if (engine.isReady() && style.isFile) {
            runCatching { engine.synthesize(text, style, speed) }.getOrNull()
                ?.let { return it to "On-device neural ($preset)" }
        }
        return null
    }

    private fun builtInSupertonic(): SupertonicEngine {
        val current = supertonic
        if (current != null) return current
        return SupertonicEngine(SupertonicDownloader.modelDir(context)).also { supertonic = it }
    }

    private suspend fun playPcm(
        audioData: SynthesizedAudio,
        pitch: Float,
        playbackSpeed: Float,
        engineLabel: String,
        expectedGen: Int,
    ) = withContext(Dispatchers.IO) {
        if (generation.get() != expectedGen || audioData.pcm16.isEmpty()) return@withContext
        context.museDive.status.activeVoiceEngine.value = engineLabel
        val speechFrames = audioData.pcm16.size
        // Append 700ms trailing silence and time drain from actual audio start (not pre-write) so
        // Sonic pitch/speed resampler, AudioFlinger, and speaker/Bluetooth buffers flush every last word.
        val tailSilence = ShortArray((audioData.sampleRate * 7 / 10).coerceAtLeast(4096))
        val totalFrames = speechFrames + tailSilence.size
        val minBuf = AudioTrack.getMinBufferSize(
            audioData.sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)
        val bufferBytes = maxOf(minBuf * 2, minOf(totalFrames * 2, audioData.sampleRate))
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(audioData.sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        activeTrack = track
        try {
            val safePitch = pitch.coerceIn(AppPrefs.MIN_PITCH, AppPrefs.MAX_PITCH)
            val safeSpeed = playbackSpeed.coerceIn(0.70f, 1.40f)
            val needsResampler = kotlin.math.abs(safePitch - 1.0f) > 0.01f || kotlin.math.abs(safeSpeed - 1.0f) > 0.01f
            if (needsResampler) {
                runCatching {
                    track.playbackParams = PlaybackParams().setPitch(safePitch).setSpeed(safeSpeed)
                }
            }
            if (generation.get() != expectedGen) return@withContext
            track.play()
            _playingAudio.value = true
            var audioStartedMs = 0L

            var writtenSpeech = 0
            val chunk = 2048
            while (generation.get() == expectedGen && writtenSpeech < speechFrames) {
                val count = minOf(chunk, speechFrames - writtenSpeech)
                val written = track.write(audioData.pcm16, writtenSpeech, count)
                if (written <= 0) break
                writtenSpeech += written
                if (audioStartedMs == 0L && (track.playbackHeadPosition.toLong() and 0xFFFFFFFFL) > 0L) {
                    audioStartedMs = SystemClock.uptimeMillis()
                }
            }
            var writtenTail = 0
            while (generation.get() == expectedGen && writtenTail < tailSilence.size) {
                val count = minOf(chunk, tailSilence.size - writtenTail)
                val written = track.write(tailSilence, writtenTail, count)
                if (written <= 0) break
                writtenTail += written
                if (audioStartedMs == 0L && (track.playbackHeadPosition.toLong() and 0xFFFFFFFFL) > 0L) {
                    audioStartedMs = SystemClock.uptimeMillis()
                }
            }

            // Wait until BOTH playbackHeadPosition reaches the end of speech+700ms tail AND full wall-clock duration
            // measured from actual playback start has elapsed before releasing the track.
            val totalWritten = writtenSpeech + writtenTail
            if (generation.get() == expectedGen && totalWritten > 0) {
                if (audioStartedMs == 0L) audioStartedMs = SystemClock.uptimeMillis()
                val expectedTotalMs = ((totalWritten.toDouble() * 1000.0) / (audioData.sampleRate * safeSpeed)).toLong().coerceAtLeast(250L)
                val deadline = audioStartedMs + expectedTotalMs + 3000L
                while (generation.get() == expectedGen && SystemClock.uptimeMillis() < deadline) {
                    val elapsedMs = SystemClock.uptimeMillis() - audioStartedMs
                    val playedFrames = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    if (playedFrames >= totalWritten.toLong() && elapsedMs >= expectedTotalMs) break
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) break
                    Thread.sleep(25L)
                }
            }
        } catch (_: Throwable) {
            // Stop or interrupted during playback.
        } finally {
            _playingAudio.value = false
            if (activeTrack === track) activeTrack = null
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private suspend fun speakSystemChunkAndWait(
        text: String,
        isJapanese: Boolean,
        speed: Float,
        pitch: Float,
        expectedGen: Int,
    ) {
        if (!ready.await() || generation.get() != expectedGen) return
        context.museDive.status.activeVoiceEngine.value = "System TTS fallback"
        if (isJapanese) {
            tts.language = Locale.JAPANESE
        } else {
            tts.language = Locale.US
            val female = preferredFemaleVoice ?: pickNaturalFemaleEnglishVoice(tts)?.also { preferredFemaleVoice = it }
            if (female != null) runCatching { tts.voice = female }
        }
        val safeSpeed = speed.coerceIn(AppPrefs.MIN_SPEED, AppPrefs.MAX_SPEED)
        tts.setSpeechRate(safeSpeed)
        tts.setPitch(pitch.coerceIn(AppPrefs.MIN_PITCH, AppPrefs.MAX_PITCH))
        tts.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
        if (generation.get() != expectedGen) return

        val utteranceId = "reply-$expectedGen-${System.nanoTime()}"
        val done = CompletableDeferred<Unit>()
        ttsWaiters[utteranceId] = done
        _playingAudio.value = true
        try {
            val queued = tts.speak(text, TextToSpeech.QUEUE_ADD, null, utteranceId)
            if (queued == TextToSpeech.SUCCESS) {
                val timeoutMs = ((text.length * 160L / safeSpeed).toLong() + 5000L).coerceIn(6000L, 45_000L)
                withTimeoutOrNull(timeoutMs) { done.await() }
            }
        } finally {
            ttsWaiters.remove(utteranceId)
            _playingAudio.value = false
        }
    }

    fun stop() {
        interrupt()
    }

    fun shutdown() {
        stop()
        supertonic?.close()
        customSupertonic?.second?.close()
        customPiper?.second?.close()
        tts.shutdown()
    }

    private fun idle() {
        _playingAudio.value = false
        _speaking.value = false
        audio.abandonAudioFocusRequest(focus)
    }

    private fun decodeWavPcm16(file: File): SynthesizedAudio? {
        if (!file.isFile) return null
        return runCatching {
            val bytes = file.readBytes()
            if (bytes.size < 44) return null
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var pos = 12
            var channels = 1
            var rate = 16000
            while (pos + 8 <= bytes.size) {
                val id = String(bytes, pos, 4, Charsets.US_ASCII)
                val size = bb.getInt(pos + 4)
                pos += 8
                if (size < 0 || pos + size > bytes.size) break
                if (id == "fmt " && size >= 16) {
                    channels = bb.getShort(pos + 2).toInt() and 0xFFFF
                    rate = bb.getInt(pos + 4)
                } else if (id == "data") {
                    val frames = size / (2 * channels)
                    val pcm = ShortArray(frames)
                    var p = pos
                    for (i in 0 until frames) {
                        pcm[i] = bb.getShort(p)
                        p += 2 * channels
                    }
                    return SynthesizedAudio(pcm, rate)
                }
                pos += size + (size and 1)
            }
            null
        }.getOrNull()
    }

    companion object {
        /** One sentence per pass (capped at 140 chars) for on-device neural synthesis stability. */
        private const val MAX_NEURAL_SENTENCE_CHARS = 140
        /** Sentence chunk ceiling for Android system TTS fallback. */
        private const val MAX_CHUNK_CHARS = 240

        /** Kana or kanji: the reply is Japanese whatever the phone's language. */
        private val JAPANESE = Regex("[\\u3040-\\u30ff\\u4e00-\\u9fff]")

        /** Picks the highest-quality female en-US voice installed on the tablet for fallback TTS. */
        internal fun pickNaturalFemaleEnglishVoice(tts: TextToSpeech): Voice? = runCatching {
            val voices = tts.voices.orEmpty().filter {
                it.locale.language.equals("en", ignoreCase = true) && !it.isNetworkConnectionRequired
            }
            if (voices.isEmpty()) return null
            voices.maxByOrNull { scoreFemaleVoice(it) }
        }.getOrNull()

        private fun scoreFemaleVoice(v: Voice): Int {
            val name = v.name.lowercase()
            var score = v.quality
            if (v.locale.country.equals("US", ignoreCase = true)) score += 120
            if (name.contains("female") || name.contains("sfg") || name.contains("tpf") ||
                name.contains("iob") || name.contains("iog") || name.contains("f00") || name.contains("wavenet")
            ) score += 200
            if (name.contains("male") && !name.contains("female")) score -= 250
            if (name.contains("local") || name.contains("neural") || name.contains("hd")) score += 80
            return score
        }
    }
}
