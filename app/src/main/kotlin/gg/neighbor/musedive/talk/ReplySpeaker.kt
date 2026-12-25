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
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Speaks Tofu's replies using:
 * 1. Jeffrey's imported custom voice pack (Supertonic style, Piper/VITS ONNX, or Reference WAV pack), or
 * 2. Built-in open-weight Supertonic-2 on-device neural young female English voice (F1/F2/F3, 44.1 kHz), with
 * 3. Tuned female Android system text-to-speech as automatic fallback when offline/not downloaded or on failure.
 */
class ReplySpeaker(private val context: Context) {
    private val ready = CompletableDeferred<Boolean>()
    private val pending = AtomicInteger(0)
    private val generation = AtomicInteger(0)
    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()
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
            override fun onDone(utteranceId: String?) = finishedIfCurrent(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finishedIfCurrent(utteranceId)
            override fun onStop(utteranceId: String?, interrupted: Boolean) = finishedIfCurrent(utteranceId)
        })
    }

    private fun finishedIfCurrent(utteranceId: String?) {
        val gen = utteranceId?.substringAfter("reply-", "")?.substringBefore("-")?.toIntOrNull()
        if (gen == null || gen == generation.get()) finished()
    }

    fun currentGeneration(): Int = generation.get()

    /** Cuts off any active TTS playback immediately and invalidates in-flight synthesis from prior turns. */
    fun interrupt(): Int {
        val next = generation.incrementAndGet()
        val track = activeTrack
        activeTrack = null
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.stop() }
        runCatching { tts.stop() }
        pending.set(0)
        idle()
        return next
    }

    suspend fun speak(reply: String, expectedGen: Int = generation.get()) {
        val text = FinishNotice.speakable(reply).trim()
        if (text.isEmpty() || generation.get() != expectedGen) return
        val prefs = context.museDive.prefs
        val mode = prefs.voiceMode.value
        val speed = prefs.voiceSpeed.value
        val pitch = prefs.voicePitch.value
        val isJapanese = JAPANESE.containsMatchIn(text)

        if (mode != AppPrefs.VOICE_SYSTEM && !isJapanese) {
            val neural = withContext(Dispatchers.Default) {
                if (generation.get() != expectedGen) return@withContext null
                synthesizeOnDevice(text, mode, prefs.voicePreset.value, speed)
            }
            if (generation.get() != expectedGen) return
            if (neural != null) {
                playPcm(neural.first, pitch, neural.second, expectedGen)
                return
            }
        }
        if (generation.get() != expectedGen) return
        speakSystemFallback(text, isJapanese, speed, pitch, expectedGen)
    }

    /** Plays a short cheerful sample with the current voice, speed, and pitch settings (used in Details). */
    suspend fun testPlay() {
        val gen = interrupt()
        speak("Hi Jeffrey! I'm Tofu, ready whenever you need me.", gen)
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
                        // Synthesize with built-in Supertonic using the reference pack's calibrated pitch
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

        // Built-in on-device Supertonic-2 natural young female voice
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
        engineLabel: String,
        expectedGen: Int,
    ) = withContext(Dispatchers.IO) {
        if (generation.get() != expectedGen || audioData.pcm16.isEmpty()) return@withContext
        context.museDive.status.activeVoiceEngine.value = engineLabel
        if (pending.getAndIncrement() == 0) {
            _speaking.value = true
            audio.requestAudioFocus(focus)
        }
        val bytes = audioData.pcm16.size * 2
        val minBuf = AudioTrack.getMinBufferSize(
            audioData.sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)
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
            .setBufferSizeInBytes(maxOf(minBuf, minOf(bytes, audioData.sampleRate * 2)))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        activeTrack = track
        try {
            val safePitch = pitch.coerceIn(AppPrefs.MIN_PITCH, AppPrefs.MAX_PITCH)
            runCatching {
                track.playbackParams = PlaybackParams().setPitch(safePitch).setSpeed(1.0f)
            }
            if (generation.get() != expectedGen) return@withContext
            track.play()
            var offset = 0
            val chunk = 2048
            while (generation.get() == expectedGen && offset < audioData.pcm16.size) {
                val count = minOf(chunk, audioData.pcm16.size - offset)
                val written = track.write(audioData.pcm16, offset, count)
                if (written <= 0) break
                offset += written
            }
            if (generation.get() == expectedGen) {
                // Allow AudioTrack buffer to drain cleanly, checking for interrupt along the way.
                val drainMs = ((minBuf.toLong() * 1000L) / (audioData.sampleRate * 2L)).coerceIn(80L, 450L)
                var waited = 0L
                while (waited < drainMs && generation.get() == expectedGen) {
                    val step = minOf(30L, drainMs - waited)
                    Thread.sleep(step)
                    waited += step
                }
            }
        } catch (_: Throwable) {
            // Stop or interrupted during playback.
        } finally {
            if (activeTrack === track) activeTrack = null
            runCatching { track.stop() }
            runCatching { track.release() }
            if (generation.get() == expectedGen) finished()
        }
    }

    private suspend fun speakSystemFallback(
        text: String,
        isJapanese: Boolean,
        speed: Float,
        pitch: Float,
        expectedGen: Int,
    ) {
        if (!ready.await() || generation.get() != expectedGen) return
        context.museDive.status.activeVoiceEngine.value = "System TTS fallback"
        if (pending.getAndIncrement() == 0) {
            _speaking.value = true
            audio.requestAudioFocus(focus)
        }
        if (isJapanese) {
            tts.language = Locale.JAPANESE
        } else {
            tts.language = Locale.US
            val female = preferredFemaleVoice ?: pickNaturalFemaleEnglishVoice(tts)?.also { preferredFemaleVoice = it }
            if (female != null) runCatching { tts.voice = female }
        }
        tts.setSpeechRate(speed.coerceIn(AppPrefs.MIN_SPEED, AppPrefs.MAX_SPEED))
        tts.setPitch(pitch.coerceIn(AppPrefs.MIN_PITCH, AppPrefs.MAX_PITCH))
        tts.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
        if (generation.get() != expectedGen) {
            finished()
            return
        }
        tts.speak(text, TextToSpeech.QUEUE_ADD, null, "reply-$expectedGen-${System.nanoTime()}")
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

    private fun finished() {
        if (pending.decrementAndGet() <= 0) {
            pending.set(0)
            idle()
        }
    }

    private fun idle() {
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
