// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.talk

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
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
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
    /** True only while MediaPlayer or system TTS is actively outputting audio (used to time AEC barge-in). */
    val playingAudio: StateFlow<Boolean> = _playingAudio.asStateFlow()

    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .build()

    @Volatile private var activePlayer: MediaPlayer? = null
    @Volatile private var activePlayerDone: CompletableDeferred<Unit>? = null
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
        val player = activePlayer
        activePlayer = null
        val done = activePlayerDone
        activePlayerDone = null
        runCatching { if (player?.isPlaying == true) player.stop() }
        done?.complete(Unit)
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

            // For on-device neural voices, synthesize one sentence at a time (<= 140 chars) at native
            // 1.0x duration so Supertonic-2 never squashes or clips final words, and let MediaPlayer's
            // PlaybackParams apply speed & pitch cleanly with full audio pipeline draining.
            val chunks = if (mode != AppPrefs.VOICE_SYSTEM) {
                SupertonicEngine.splitSentencesForSpeech(fullText, MAX_NEURAL_SENTENCE_CHARS)
            } else {
                SupertonicEngine.chunkText(fullText, MAX_CHUNK_CHARS)
            }

            coroutineScope {
                var prefetched: Deferred<Pair<SynthesizedAudio, String>?>? = null
                try {
                    for (i in chunks.indices) {
                        if (generation.get() != expectedGen) return@coroutineScope
                        val chunk = chunks[i]
                        val isJapanese = JAPANESE.containsMatchIn(chunk)
                        var playedNeural = false
                        if (mode != AppPrefs.VOICE_SYSTEM && !isJapanese) {
                            var neural = if (prefetched != null) {
                                val res = prefetched.await()
                                prefetched = null
                                res
                            } else {
                                withContext(Dispatchers.Default) {
                                    if (generation.get() != expectedGen) return@withContext null
                                    synthesizeOnDevice(chunk, mode, preset, 1.0f)
                                }
                            }
                            if (generation.get() != expectedGen) return@coroutineScope
                            // Guard against Supertonic's occasional silent/half-silent noise seed by retrying once.
                            if (neural != null && !hasAudibleSpeech(neural.first.pcm16, chunk)) {
                                neural = withContext(Dispatchers.Default) {
                                    if (generation.get() != expectedGen) return@withContext null
                                    synthesizeOnDevice(chunk, mode, preset, 1.0f)
                                }
                            }
                            if (generation.get() != expectedGen) return@coroutineScope
                            // Pre-synthesize the next sentence while the current one plays so there is no gap.
                            if (i + 1 < chunks.size) {
                                val nextChunk = chunks[i + 1]
                                if (!JAPANESE.containsMatchIn(nextChunk)) {
                                    prefetched = async(Dispatchers.Default) {
                                        if (generation.get() != expectedGen) return@async null
                                        synthesizeOnDevice(nextChunk, mode, preset, 1.0f)
                                    }
                                }
                            }
                            if (neural != null && hasAudibleSpeech(neural.first.pcm16, chunk)) {
                                playedNeural = playPcm(neural.first, pitch, speed, neural.second, expectedGen)
                            }
                        } else {
                            prefetched?.cancel()
                            prefetched = null
                        }
                        if (!playedNeural && generation.get() == expectedGen) {
                            speakSystemChunkAndWait(chunk, isJapanese, speed, pitch, expectedGen)
                        }
                    }
                } finally {
                    prefetched?.cancel()
                }
            }
        }
    }

    private fun hasAudibleSpeech(pcm: ShortArray, text: String): Boolean {
        if (pcm.size < 1600) return false
        val overallRms = gg.neighbor.musedive.tofu.ContinuousVad.rms(pcm)
        if (overallRms < 180.0) return false
        // Catch degenerate Supertonic seeds where a multi-word sentence drops to dead silence partway through.
        if (text.length >= 25 && pcm.size >= 44100) {
            val tailStart = (pcm.size * 6) / 10
            val tailRms = gg.neighbor.musedive.tofu.ContinuousVad.rms(pcm.copyOfRange(tailStart, pcm.size))
            if (tailRms < 90.0) return false
        }
        return true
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

    /**
     * Plays synthesized PCM via Android's MediaPlayer on a temp WAV file with 300ms trailing silence.
     * Uses USAGE_MEDIA + CONTENT_TYPE_SPEECH so Samsung One UI always routes to the primary speaker/headset
     * media mixer without ducking/silencing when the mic is active, and waits for OnCompletionListener.
     */
    private suspend fun playPcm(
        audioData: SynthesizedAudio,
        pitch: Float,
        playbackSpeed: Float,
        engineLabel: String,
        expectedGen: Int,
    ): Boolean = withContext(Dispatchers.IO) {
        if (generation.get() != expectedGen || audioData.pcm16.isEmpty()) return@withContext true
        context.museDive.status.activeVoiceEngine.value = engineLabel

        val tailFrames = (audioData.sampleRate * 3 / 10).coerceAtLeast(2048) // 300ms clean tail
        val totalFrames = audioData.pcm16.size + tailFrames
        val wavFile = File(context.cacheDir, "tofu_tts_${expectedGen}_${System.nanoTime()}.wav")
        val wrote = runCatching { writePcm16Wav(wavFile, audioData.pcm16, tailFrames, audioData.sampleRate) }.isSuccess
        if (!wrote || generation.get() != expectedGen) {
            runCatching { wavFile.delete() }
            return@withContext generation.get() != expectedGen
        }

        val mp = MediaPlayer()
        val done = CompletableDeferred<Unit>()
        var ok = true
        activePlayer = mp
        activePlayerDone = done
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            mp.setDataSource(wavFile.absolutePath)
            mp.setOnCompletionListener { done.complete(Unit) }
            mp.setOnErrorListener { _, _, _ ->
                ok = false
                done.complete(Unit)
                true
            }
            mp.prepare()
            if (generation.get() != expectedGen) return@withContext true

            val safePitch = pitch.coerceIn(AppPrefs.MIN_PITCH, AppPrefs.MAX_PITCH)
            val safeSpeed = playbackSpeed.coerceIn(AppPrefs.MIN_SPEED, AppPrefs.MAX_SPEED)
            val needsParams = kotlin.math.abs(safePitch - 1.0f) > 0.01f || kotlin.math.abs(safeSpeed - 1.0f) > 0.01f
            mp.setVolume(1.0f, 1.0f)
            _playingAudio.value = true
            mp.start()
            if (needsParams) {
                runCatching {
                    mp.playbackParams = mp.playbackParams.setPitch(safePitch).setSpeed(safeSpeed)
                }
            }
            if (generation.get() != expectedGen) return@withContext true

            val expectedMs = ((totalFrames.toDouble() * 1000.0) / (audioData.sampleRate * safeSpeed)).toLong()
            val timeoutMs = (expectedMs + 5000L).coerceIn(5000L, 60_000L)
            withTimeoutOrNull(timeoutMs) { done.await() }
            ok
        } catch (_: Throwable) {
            false
        } finally {
            _playingAudio.value = false
            if (activePlayer === mp) activePlayer = null
            if (activePlayerDone === done) activePlayerDone = null
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
            runCatching { wavFile.delete() }
        }
    }

    private fun writePcm16Wav(dest: File, pcm: ShortArray, tailSilenceFrames: Int, sampleRate: Int) {
        val totalSamples = pcm.size + tailSilenceFrames
        val dataBytes = totalSamples * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1) // PCM format
            putShort(1) // mono
            putInt(sampleRate)
            putInt(sampleRate * 2) // byte rate
            putShort(2) // block align
            putShort(16) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }
        val body = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in pcm) body.putShort(s)
        // Remaining tailSilenceFrames are already zero-initialized in ByteBuffer.
        FileOutputStream(dest).use { out ->
            out.write(header.array())
            out.write(body.array())
            out.flush()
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
