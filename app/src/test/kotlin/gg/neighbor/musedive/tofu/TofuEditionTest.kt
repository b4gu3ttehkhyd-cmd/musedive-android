// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.tofu

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TofuEditionTest {
    @Test
    fun avatarManifestParsesStatesAndFps() {
        val json = """
            {
              "name": "Tofu Hoodie",
              "fps": 10,
              "idle": ["idle_1.png", "idle_2.png"],
              "blink": "blink.png",
              "talk": ["talk_1.png", "talk_2.png"],
              "listen": ["listen.png"],
              "think": ["think.png"],
              "sleep": ["off.png"]
            }
        """.trimIndent()
        val spec = TofuAvatarStore.parseManifest(json, "Fallback")
        assertEquals("Tofu Hoodie", spec.name)
        assertEquals(10f, spec.fps)
        assertEquals(listOf("idle_1.png", "idle_2.png"), spec.idle)
        assertEquals(listOf("blink.png"), spec.blink)
        assertEquals(listOf("talk_1.png", "talk_2.png"), spec.talk)
        assertEquals(listOf("off.png"), spec.off)
    }

    @Test
    fun avatarDiscoveryAndZipSlipProtection() {
        val discovered = TofuAvatarStore.discoverSpritePack(
            "MyPack",
            listOf("idle.png", "blink.png", "talk_1.png", "talk_2.png", "listen.png", "think.png"),
        )
        assertEquals(listOf("idle.png"), discovered.idle)
        assertEquals(listOf("blink.png"), discovered.blink)
        assertEquals(listOf("talk_1.png", "talk_2.png"), discovered.talk)
        assertEquals(listOf("listen.png"), discovered.listen)
        assertEquals(listOf("think.png"), discovered.think)

        assertNull(TofuAvatarStore.sanitizeZipEntry("../evil.png"))
        assertNull(TofuAvatarStore.sanitizeZipEntry("__MACOSX/._idle.png"))
        assertEquals("sprites/idle.png", TofuAvatarStore.sanitizeZipEntry("/sprites/idle.png"))
    }

    @Test
    fun continuousVadRejectsSilenceAndShortTap() {
        val vad = ContinuousVad(sampleRate = 16000)
        val quiet = ShortArray(1600) { 20 }
        repeat(15) {
            assertFalse(vad.feed(quiet) is ContinuousVad.Event.UtteranceReady)
        }
        // One 100 ms loud tap followed by silence must NOT emit an utterance.
        val tap = toneChunk(1600, freqHz = 300.0, amp = 4500.0)
        assertFalse(vad.feed(tap) is ContinuousVad.Event.UtteranceReady)
        repeat(15) {
            assertFalse(vad.feed(quiet) is ContinuousVad.Event.UtteranceReady)
        }
    }

    @Test
    fun continuousVadCapturesRealSpeechWithPreRoll() {
        val vad = ContinuousVad(sampleRate = 16000)
        val quiet = ShortArray(1600) { 15 }
        val voice = toneChunk(1600, freqHz = 240.0, amp = 5000.0)

        // Warmup + pre-roll
        repeat(5) { vad.feed(quiet) }

        // 500 ms of speech
        var sawActive = false
        repeat(5) {
            val ev = vad.feed(voice)
            if (ev is ContinuousVad.Event.SpeechActive) sawActive = true
        }
        assertTrue("Expected speech active state", sawActive)

        // Post-speech silence triggers UtteranceReady
        var ready: ShortArray? = null
        repeat(15) {
            val ev = vad.feed(quiet)
            if (ev is ContinuousVad.Event.UtteranceReady) ready = ev.pcm
        }
        assertNotNull("Expected completed utterance", ready)
        // Includes pre-roll + speech + trailing silence
        assertTrue(ready!!.size >= 1600 * 10)
    }

    @Test
    fun voicePackStyleValidationAndWavPitchDetection() {
        assertTrue(
            VoicePackStore.isSupertonicStyleJson(
                """{"style_ttl":{"dims":[1,1,2],"data":[[[0.1,0.2]]]},"style_dp":{"dims":[1,1,2],"data":[[[0.3,0.4]]]}}""",
            ),
        )
        assertFalse(VoicePackStore.isSupertonicStyleJson("""{"hello":"world"}"""))

        val wav = buildTestWav(sampleRate = 16000, freqHz = 240.0, seconds = 0.5)
        val detected = VoicePackStore.estimateWavPitchHz(wav)
        assertNotNull(detected)
        assertTrue("Expected ~240 Hz, got $detected", detected!! in 225f..255f)
        val mult = VoicePackStore.pitchMultiplierFromF0(detected)
        assertTrue("Expected slight upward pitch multiplier, got $mult", mult in 1.0f..1.2f)
    }

    @Test
    fun supertonicPreprocessAndPiperPhonemeMapping() {
        val processed = SupertonicEngine.preprocessText("Hi Jeffrey! 👋", "en")
        assertEquals("<en>Hi Jeffrey!</en>", processed)

        val chunks = SupertonicEngine.chunkText("First sentence. Second sentence. Third sentence.", 32)
        assertTrue(chunks.size >= 2)

        val map = mapOf(
            "_" to longArrayOf(0),
            "^" to longArrayOf(1),
            "$" to longArrayOf(2),
            "h" to longArrayOf(10),
            "i" to longArrayOf(11),
            " " to longArrayOf(3),
        )
        val ids = PiperVitsEngine.textToPhonemeIds("hi", map)
        assertTrue(ids.first() == 1L && ids.last() == 2L && ids.contains(10L) && ids.contains(11L))
    }

    @Test
    fun wakePhraseMatcherHandlesSensitivityMediaAndReplyEcho() {
        // Basic exact match across sensitivities
        assertTrue(WakePhraseMatcher.matches(listOf("hey tofu"), floatArrayOf(0.85f), WakeSensitivity.LOW))
        assertTrue(WakePhraseMatcher.matches(listOf("Hey, Tofu!"), floatArrayOf(0.82f), WakeSensitivity.MEDIUM))

        // Close phonetic variant accepted on Medium, rejected on Low
        assertTrue(WakePhraseMatcher.matches(listOf("hey tofo"), floatArrayOf(0.80f), WakeSensitivity.MEDIUM))
        assertFalse(WakePhraseMatcher.matches(listOf("hey tofo"), floatArrayOf(0.80f), WakeSensitivity.LOW))

        // Long Reel/video narration containing "hey tofu" is rejected
        val longReel = "welcome back everyone today we are cooking hey tofu stir fry in ten minutes flat"
        assertFalse(WakePhraseMatcher.matches(listOf(longReel), floatArrayOf(0.95f), WakeSensitivity.LOW))
        assertFalse(WakePhraseMatcher.matches(listOf(longReel), floatArrayOf(0.95f), WakeSensitivity.MEDIUM))

        // Media playing tightens matching: partial & low-confidence rejected, clear final exact match accepted
        assertFalse(
            WakePhraseMatcher.matches(
                listOf("hey tofu"),
                floatArrayOf(0.65f),
                WakeSensitivity.MEDIUM,
                mediaPlaying = true,
                isPartial = false,
            ),
        )
        assertFalse(
            WakePhraseMatcher.matches(
                listOf("hey tofu"),
                floatArrayOf(0.90f),
                WakeSensitivity.MEDIUM,
                mediaPlaying = true,
                isPartial = true,
            ),
        )
        assertTrue(
            WakePhraseMatcher.matches(
                listOf("hey tofu"),
                floatArrayOf(0.90f),
                WakeSensitivity.MEDIUM,
                mediaPlaying = true,
                isPartial = false,
            ),
        )

        // Tofu's own recent reply echo is ignored
        assertFalse(
            WakePhraseMatcher.matches(
                listOf("hey tofu here"),
                floatArrayOf(0.92f),
                WakeSensitivity.HIGH,
                recentReplyText = "Sure thing, hey tofu here to help you with that!",
            ),
        )
    }

    private fun toneChunk(samples: Int, freqHz: Double, amp: Double, rate: Int = 16000): ShortArray =
        ShortArray(samples) { i -> (sin(2.0 * PI * freqHz * i / rate) * amp).toInt().toShort() }

    private fun buildTestWav(sampleRate: Int, freqHz: Double, seconds: Double): ByteArray {
        val count = (sampleRate * seconds).toInt()
        val dataBytes = count * 2
        val bb = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".encodeToByteArray()).putInt(36 + dataBytes)
        bb.put("WAVEfmt ".encodeToByteArray()).putInt(16).putShort(1).putShort(1)
        bb.putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
        bb.put("data".encodeToByteArray()).putInt(dataBytes)
        for (i in 0 until count) {
            val s = (sin(2.0 * PI * freqHz * i / sampleRate) * 14000.0).toInt().toShort()
            bb.putShort(s)
        }
        return bb.array()
    }
}
