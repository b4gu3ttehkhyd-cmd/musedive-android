// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.tofu

import gg.neighbor.musedive.AppPrefs

enum class WakeSensitivity {
    LOW,
    MEDIUM,
    HIGH;

    companion object {
        fun fromPref(value: String): WakeSensitivity = when (value.lowercase()) {
            AppPrefs.WAKE_LOW -> LOW
            AppPrefs.WAKE_HIGH -> HIGH
            else -> MEDIUM
        }
    }
}

/**
 * Matches the "hey Tofu" wake phrase from speech recognition hypotheses while rejecting
 * long background/Reel narration and requiring stricter confidence when media playback is active.
 */
object WakePhraseMatcher {
    private val EXACT_PHRASES = listOf("hey tofu")
    private val MEDIUM_VARIANTS = listOf(
        "hey tofu",
        "hey tofo",
        "hey tophu",
        "hey to foo",
        "hey toe foo",
        "hey to full",
        "hay tofu",
        "hey tofuu",
        "hey tofu's",
        "hey toofoo",
    )
    private val HIGH_VARIANTS = MEDIUM_VARIANTS + listOf(
        "hi tofu",
        "ok tofu",
        "okay tofu",
        "hey toefu",
        "hey tough",
        "a tofu",
    )

    fun matches(
        hypotheses: List<String>,
        confidences: FloatArray? = null,
        sensitivity: WakeSensitivity = WakeSensitivity.MEDIUM,
        mediaPlaying: Boolean = false,
        isPartial: Boolean = false,
        recentReplyText: String = "",
    ): Boolean {
        if (hypotheses.isEmpty()) return false
        val replyNorm = normalize(recentReplyText)

        for ((index, raw) in hypotheses.withIndex()) {
            val text = normalize(raw)
            if (text.isEmpty()) continue

            // Ignore echoes that look like a slice of Tofu's own recent reply.
            if (replyNorm.length >= 12 && text.length >= 10 && replyNorm.contains(text)) {
                continue
            }

            val words = text.split(' ').filter { it.isNotEmpty() }
            if (words.isEmpty()) continue

            val confidence = confidences?.getOrNull(index) ?: -1f
            if (matchesSingle(text, words, confidence, sensitivity, mediaPlaying, isPartial)) {
                return true
            }
        }
        return false
    }

    /** Returns any trailing command spoken in the same breath after "hey Tofu", or empty if only the wake phrase was said. */
    fun trailingCommand(hypotheses: List<String>): String {
        for (raw in hypotheses) {
            val text = normalize(raw)
            for (phrase in HIGH_VARIANTS) {
                val idx = text.indexOf(phrase)
                if (idx >= 0) {
                    val after = text.substring(idx + phrase.length).trim()
                    if (after.split(' ').count { it.isNotEmpty() } >= 2) return after
                }
            }
        }
        return ""
    }

    private fun matchesSingle(
        text: String,
        words: List<String>,
        confidence: Float,
        sensitivity: WakeSensitivity,
        mediaPlaying: Boolean,
        isPartial: Boolean,
    ): Boolean {
        // When Reels or other media audio is playing, tighten rules to avoid false wakes.
        val effective = when {
            mediaPlaying && sensitivity == WakeSensitivity.HIGH -> WakeSensitivity.MEDIUM
            mediaPlaying && sensitivity == WakeSensitivity.MEDIUM -> WakeSensitivity.LOW
            else -> sensitivity
        }

        // Never wake from a partial hypothesis while media is playing (wait for a clean final check).
        if (mediaPlaying && isPartial && effective == WakeSensitivity.LOW) return false

        val minConfidence = when (effective) {
            WakeSensitivity.LOW -> if (mediaPlaying) 0.78f else 0.70f
            WakeSensitivity.MEDIUM -> if (mediaPlaying) 0.65f else 0.50f
            WakeSensitivity.HIGH -> 0.30f
        }
        // Android/Samsung on-device recognizers often report 0.0f when confidence is unavailable; only reject strictly positive low scores.
        if (confidence > 0f && confidence < minConfidence) return false

        // Reject wake phrase buried deep inside long continuous Reel/video narration.
        val maxWords = when (effective) {
            WakeSensitivity.LOW -> 5
            WakeSensitivity.MEDIUM -> 8
            WakeSensitivity.HIGH -> 12
        }
        if (words.size > maxWords) return false

        val allowed = when (effective) {
            WakeSensitivity.LOW -> EXACT_PHRASES
            WakeSensitivity.MEDIUM -> MEDIUM_VARIANTS
            WakeSensitivity.HIGH -> HIGH_VARIANTS
        }

        for (phrase in allowed) {
            val paddedText = " $text "
            val paddedPhrase = " $phrase "
            if (paddedText.contains(paddedPhrase)) {
                if (effective == WakeSensitivity.LOW) {
                    // Require the wake phrase near the start of a short utterance.
                    if (text.startsWith(phrase) || words.size <= 3) return true
                } else {
                    return true
                }
            }
        }

        // High sensitivity only (and never during media playback): allow standalone "tofu".
        if (effective == WakeSensitivity.HIGH && !mediaPlaying && words.size <= 2 && "tofu" in words) {
            return true
        }
        return false
    }

    internal fun normalize(raw: String): String = raw
        .lowercase()
        .replace(Regex("[^a-z0-9'\\s]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}
