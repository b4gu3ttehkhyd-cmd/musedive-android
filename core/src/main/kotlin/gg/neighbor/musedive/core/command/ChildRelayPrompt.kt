// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

/**
 * Pure-Kotlin relay prompts sent from a locked Child device through Tofu/Muse to the Parent phone
 * for immediate tamper alerts and "Request More Time" messages.
 */
object ChildRelayPrompt {
    const val TIME_REQUEST_CODE = "time_request"

    fun tamperAlert(code: String, message: String, epochMs: Long): String {
        val safeCode = code.replace('"', '\'').trim()
        val safeMsg = message.replace('"', '\'').replace('\n', ' ').trim().take(240)
        return "[MUSEDIVE_CHILD_ALERT code=$safeCode epoch_ms=$epochMs] " +
            "Child device triggered a safety/tamper alert ($safeCode: $safeMsg). " +
            "Immediately push this alert to the parent's MuseDive device using " +
            "phone.parent_sync(action=\"push_alert\", code=\"$safeCode\", message=\"$safeMsg\", epoch_ms=$epochMs) " +
            "and notify the parent. Reply OK."
    }

    fun timeRequest(
        targetKey: String,
        targetLabel: String,
        minutes: Int,
        note: String,
        epochMs: Long,
    ): String {
        val msg = encodeTimeRequestMessage(targetKey, targetLabel, minutes, note)
        val safeMsg = msg.replace('"', '\'').replace('\n', ' ').trim().take(240)
        return "[MUSEDIVE_TIME_REQUEST target=$targetKey minutes=$minutes epoch_ms=$epochMs] " +
            "Child requested +${minutes}m more time for $targetLabel. " +
            "Immediately push this request to the parent's MuseDive device using " +
            "phone.parent_sync(action=\"push_alert\", code=\"$TIME_REQUEST_CODE\", message=\"$safeMsg\", epoch_ms=$epochMs). " +
            "Reply OK."
    }

    /** Sent when the child phone connects or wakes on keepalive so Parent flushes queued offline commands immediately. */
    fun deviceOnline(
        epochMs: Long,
        lockMode: String,
        batteryPct: Int?,
        charging: Boolean?,
        statusJson: String? = null,
    ): String {
        val extras = buildString {
            batteryPct?.let { append(", battery_pct=$it") }
            charging?.let { append(", charging=$it") }
            val cleanStatus = statusJson?.replace('\n', ' ')?.trim()
            if (!cleanStatus.isNullOrEmpty() && cleanStatus.length <= MAX_BEACON_STATUS_CHARS &&
                cleanStatus.startsWith('{') && cleanStatus.endsWith('}')
            ) {
                append(", status_json=$cleanStatus")
            }
        }
        return "[MUSEDIVE_CHILD_ONLINE epoch_ms=$epochMs lock_mode=$lockMode] " +
            "Child device is online now. Immediately notify the parent's MuseDive device using " +
            "phone.parent_sync(action=\"child_online\", last_seen_ms=$epochMs$extras). Reply OK."
    }

    private const val MAX_BEACON_STATUS_CHARS = 1600

    /** Encodes structured metadata into the alert message so ParentScreen can offer one-tap Approve. */
    fun encodeTimeRequestMessage(
        targetKey: String,
        targetLabel: String,
        minutes: Int,
        note: String = "",
    ): String {
        val cleanKey = targetKey.trim().replace("|", "")
        val cleanLabel = targetLabel.trim().replace("|", "")
        val cleanNote = note.trim().replace("|", "").take(80)
        val suffix = if (cleanNote.isNotEmpty()) " — \"$cleanNote\"" else ""
        return "REQ|$cleanKey|$minutes|$cleanLabel: Requested +${minutes}m for $cleanLabel$suffix"
    }

    data class ParsedTimeRequest(
        val targetKey: String,
        val minutes: Int,
        val displayText: String,
    )

    fun parseTimeRequestMessage(message: String): ParsedTimeRequest? {
        if (!message.startsWith("REQ|")) return null
        val parts = message.split('|', limit = 4)
        if (parts.size < 4) return null
        val key = parts[1].trim().takeIf { it.isNotEmpty() } ?: return null
        val mins = parts[2].trim().toIntOrNull()?.coerceIn(1, 240) ?: return null
        val display = parts[3].trim().ifEmpty { "Requested +${mins}m for $key" }
        return ParsedTimeRequest(targetKey = key, minutes = mins, displayText = display)
    }
}
