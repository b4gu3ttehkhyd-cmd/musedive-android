// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.tofu

/**
 * Decides whether Tofu should speak a reply aloud or execute silently.
 * Normal successful tablet-control actions run silently (with short on-screen status only).
 * Tofu speaks when a command fails/is blocked, needs user choice/approval, when the user asked
 * a question, or during normal non-control conversation.
 */
object ControlSpeechPolicy {
    private val POLITE_PREFIXES = listOf(
        "hey tofu ", "tofu ", "please ", "can you please ", "could you please ",
        "can you ", "could you ", "would you ", "just ", "go ahead and ",
    )

    private val QUESTION_STARTS = listOf(
        "what ", "what's ", "whats ", "why ", "why's ", "how ", "how's ",
        "who ", "who's ", "when ", "where ", "which ", "whose ",
        "is ", "are ", "was ", "were ", "do ", "does ", "did ",
        "tell me", "explain", "summarize", "read ", "describe", "translate", "define",
        "check if", "let me know", "do you know", "do you think", "can you tell", "could you tell",
    )

    private val QUESTION_CONTAINS = listOf(
        " tell me ", " what is ", " what's ", " how many ", " how much ",
        " read this", " read that", " explain ", " summarize ",
    )

    private val CONTROL_STARTS = listOf(
        "scroll", "swipe", "tap ", "tap", "click", "press ", "open ", "launch ",
        "close ", "go back", "go home", "back", "home", "next", "previous", "prev",
        "type ", "enter ", "search ", "pause", "play", "resume", "mute", "unmute",
        "like ", "like", "unlike", "heart", "follow", "unfollow", "bookmark", "save ",
        "share ", "refresh", "reload", "volume ", "screenshot", "switch to ",
        "turn on ", "turn off ", "copy", "paste", "delete ", "clear ", "skip",
    )

    private val SPEAK_REPLY_MARKERS = listOf(
        // Needs choice or approval
        "which one", "would you like", "do you want", "should i", "want me to",
        "confirm", "approval", "approve", "choose", "select one", "pick one",
        "permission", "allow", "sign in", "log in", "password", "passcode", "captcha",
        // Command failed or blocked
        "failed", "couldn't", "could not", "can't", "cannot", "unable",
        "blocked", "excluded", "paused", "not allowed", "not found", "didn't find",
        "no such", "error", "sorry", "stopped", "unavailable", "not connected", "try again",
    )

    fun shouldSpeakReply(
        heardText: String,
        replyText: String,
        actedOnTablet: Boolean,
        commandFailedOrBlocked: Boolean,
    ): Boolean {
        if (commandFailedOrBlocked) return true
        if (looksLikeQuestion(heardText)) return true
        if (replyNeedsUserOrReportsProblem(replyText)) return true
        if (actedOnTablet || looksLikeTabletCommand(heardText)) return false
        return true
    }

    fun looksLikeQuestion(heardText: String): Boolean {
        val raw = heardText.trim()
        if (raw.isEmpty()) return false
        if ('?' in raw) return true
        val norm = normalize(raw)
        val stripped = stripPolitePrefix(norm)
        if (QUESTION_STARTS.any { norm.startsWith(it) || stripped.startsWith(it) }) return true
        val padded = " $norm "
        return QUESTION_CONTAINS.any { it in padded }
    }

    fun looksLikeTabletCommand(heardText: String): Boolean {
        val norm = normalize(heardText)
        if (norm.isEmpty()) return false
        val stripped = stripPolitePrefix(norm)
        return CONTROL_STARTS.any { cmd ->
            if (cmd.endsWith(" ")) stripped.startsWith(cmd)
            else stripped == cmd || stripped.startsWith("$cmd ")
        }
    }

    fun replyNeedsUserOrReportsProblem(replyText: String): Boolean {
        val raw = replyText.trim()
        if (raw.isEmpty()) return false
        if ('?' in raw) return true
        val norm = normalize(raw)
        return SPEAK_REPLY_MARKERS.any { it in norm }
    }

    private fun stripPolitePrefix(norm: String): String {
        var cur = norm
        var changed = true
        while (changed) {
            changed = false
            for (p in POLITE_PREFIXES) {
                if (cur.startsWith(p)) {
                    cur = cur.removePrefix(p).trimStart()
                    changed = true
                }
            }
        }
        return cur
    }

    private fun normalize(text: String): String = text
        .lowercase()
        .replace(Regex("[^a-z0-9'\\s]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}
