// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Unified online/offline presence state for the child device across controller, health JSON, and UI. */
enum class ChildOnlineState(val wire: String) {
    /** Child was heard from within the freshness window and has no newer reachability failure. */
    ONLINE("online"),
    /** Child is stale, unreachable, explicitly offline, or parent is disconnected from Muse. */
    OFFLINE("offline"),
    /** Child has never been seen yet (no heartbeat, snapshot, frame, or alert received). */
    UNKNOWN("unknown"),
}

/** Evaluated child presence snapshot at [evaluatedAtMs]. Single source of truth for controller and UI. */
data class ChildPresence(
    val state: ChildOnlineState = ChildOnlineState.UNKNOWN,
    val lastSeenMs: Long = 0L,
    val ageMs: Long? = null,
    val unreachableSinceMs: Long = 0L,
    val parentLinkConnected: Boolean = true,
    val evaluatedAtMs: Long = 0L,
    val reason: String = ChildPresencePolicy.REASON_NEVER_SEEN,
) {
    val isOnline: Boolean get() = state == ChildOnlineState.ONLINE
    val isOffline: Boolean get() = state == ChildOnlineState.OFFLINE
    val hasBeenSeen: Boolean get() = lastSeenMs > 0L

    /** Short status label consistent across Parent Dashboard, Parent Settings, and Home summary. */
    val statusLabel: String
        get() = when (state) {
            ChildOnlineState.ONLINE -> "Online"
            ChildOnlineState.OFFLINE -> when (reason) {
                ChildPresencePolicy.REASON_PARENT_DISCONNECTED -> "Parent Offline"
                ChildPresencePolicy.REASON_UNREACHABLE -> "Offline (Unreachable)"
                else -> "Offline"
            }
            ChildOnlineState.UNKNOWN -> when (reason) {
                ChildPresencePolicy.REASON_PARENT_DISCONNECTED -> "Parent Offline"
                else -> "Not Seen"
            }
        }
}

/**
 * Pure-Kotlin child heartbeat cadence, timestamp normalization, and online/offline freshness policy.
 * Shared by child heartbeat scheduling, [ParentSyncJson], parent controller, and parent UI so they never diverge.
 */
object ChildPresencePolicy {
    /** Child periodic heartbeat interval while awake and connected to Muse (2 min). */
    const val HEARTBEAT_AWAKE_INTERVAL_MS: Long = 2L * 60_000L

    /** Child Doze/sleep keepalive alarm interval (3 min, safely below [ONLINE_TIMEOUT_MS]). */
    const val HEARTBEAT_SLEEP_INTERVAL_MS: Long = 3L * 60_000L

    /** Minimum cooldown for forced beacons (reconnect, schedule trigger). */
    const val HEARTBEAT_MIN_COOLDOWN_MS: Long = 30_000L

    /**
     * Grace window before a seen child transitions to [ChildOnlineState.OFFLINE].
     * Strictly larger than both awake (2 min) and sleep (3 min) heartbeat intervals to prevent false offline.
     */
    const val ONLINE_TIMEOUT_MS: Long = 5L * 60_000L

    /** Minor backward parent clock/NTP adjustment tolerance before a future timestamp is treated as invalid skew. */
    const val FUTURE_CLOCK_SKEW_TOLERANCE_MS: Long = 60_000L

    /** Periodic staleness check interval while child is currently marked online. */
    const val STALE_CHECK_TICK_MS: Long = 10_000L

    /** Minimum spacing between automatic stale-presence refreshes when opening Parent Dashboard. */
    const val AUTO_REFRESH_COOLDOWN_MS: Long = 60_000L

    const val REASON_FRESH_HEARTBEAT = "fresh_heartbeat"
    const val REASON_STALE = "stale"
    const val REASON_UNREACHABLE = "unreachable"
    const val REASON_EXPLICIT_OFFLINE = "explicit_offline"
    const val REASON_PARENT_DISCONNECTED = "parent_disconnected"
    const val REASON_NEVER_SEEN = "never_seen"
    const val REASON_FUTURE_CLOCK_SKEW = "future_clock_skew"

    private const val UNIX_SECONDS_MIN = 1_000_000_000L
    private const val UNIX_SECONDS_MAX = 9_999_999_999L

    private val UNREACHABLE_REPLY_REGEX = Regex(
        "\\b(offline|unreachable|disconnected|not connected|timed out|timeout|no response|cannot reach|can't reach|unable to reach)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val SNAPSHOT_MARKER_KEYS = setOf(
        "enabled",
        "enforcement",
        "embedded_server_state",
        "groups",
        "lock_all",
        "schedule",
        "apps",
        "current_app",
        "date",
        "last_seen_ms",
        "usage_source",
        "suspended_packages",
    )

    /**
     * Returns true when the child device should emit an online heartbeat beacon.
     * Uses `< 0L` as the "never sent since boot" sentinel so early-uptime beacons after boot are never suppressed.
     */
    fun shouldSendChildHeartbeat(
        lastSentElapsedMs: Long,
        nowElapsedMs: Long,
        force: Boolean,
    ): Boolean {
        if (lastSentElapsedMs < 0L) return true
        val cooldown = if (force) HEARTBEAT_MIN_COOLDOWN_MS else HEARTBEAT_AWAKE_INTERVAL_MS
        return (nowElapsedMs - lastSentElapsedMs) >= cooldown
    }

    /** Normalizes epoch timestamps: converts 10-digit Unix seconds (years 2001–2286) to milliseconds. */
    fun normalizeEpochMs(rawMs: Long?): Long {
        if (rawMs == null || rawMs <= 0L) return 0L
        return if (rawMs in UNIX_SECONDS_MIN..UNIX_SECONDS_MAX) rawMs * 1_000L else rawMs
    }

    /**
     * Resolves a child-reported `last_seen_ms` timestamp against parent wall-clock [nowMs]:
     * - Converts Unix seconds to ms.
     * - Clamps future timestamps to [nowMs] so fast/tampered child clocks cannot cause permanent false online.
     * - Preserves older timestamps so stale/delayed beacons do not falsely resurrect an offline child.
     */
    fun resolveReportedLastSeenMs(rawMs: Long?, nowMs: Long, fallbackToNow: Boolean = true): Long {
        val normalized = normalizeEpochMs(rawMs)
        if (normalized <= 0L) return if (fallbackToNow) nowMs.coerceAtLeast(0L) else 0L
        return if (nowMs > 0L && normalized > nowMs) nowMs else normalized
    }

    /** Picks the most recent known seen timestamp across tracked heartbeat state and cached snapshot. */
    fun effectiveLastSeenMs(trackedLastSeenMs: Long, snapshot: ChildSnapshot?): Long =
        maxOf(
            normalizeEpochMs(trackedLastSeenMs),
            normalizeEpochMs(snapshot?.lastSeenMs),
            normalizeEpochMs(snapshot?.syncedAtMs),
        )

    /**
     * Evaluates child online presence deterministically from [lastSeenMs], [nowMs], reachability failures,
     * explicit offline reports, and parent link state.
     */
    fun evaluate(
        lastSeenMs: Long,
        nowMs: Long,
        unreachableSinceMs: Long = 0L,
        explicitOfflineAtMs: Long = 0L,
        parentLinkConnected: Boolean = true,
        onlineTimeoutMs: Long = ONLINE_TIMEOUT_MS,
    ): ChildPresence {
        val seen = normalizeEpochMs(lastSeenMs)
        val unreachable = normalizeEpochMs(unreachableSinceMs)
        val explicitOffline = normalizeEpochMs(explicitOfflineAtMs)

        if (seen <= 0L) {
            if (!parentLinkConnected) {
                return ChildPresence(
                    state = ChildOnlineState.UNKNOWN,
                    lastSeenMs = 0L,
                    ageMs = null,
                    unreachableSinceMs = maxOf(unreachable, explicitOffline),
                    parentLinkConnected = false,
                    evaluatedAtMs = nowMs,
                    reason = REASON_PARENT_DISCONNECTED,
                )
            }
            if (explicitOffline > 0L || unreachable > 0L) {
                val reason = if (explicitOffline >= unreachable && explicitOffline > 0L) {
                    REASON_EXPLICIT_OFFLINE
                } else {
                    REASON_UNREACHABLE
                }
                return ChildPresence(
                    state = ChildOnlineState.OFFLINE,
                    lastSeenMs = 0L,
                    ageMs = null,
                    unreachableSinceMs = maxOf(unreachable, explicitOffline),
                    parentLinkConnected = true,
                    evaluatedAtMs = nowMs,
                    reason = reason,
                )
            }
            return ChildPresence(
                state = ChildOnlineState.UNKNOWN,
                lastSeenMs = 0L,
                ageMs = null,
                unreachableSinceMs = 0L,
                parentLinkConnected = true,
                evaluatedAtMs = nowMs,
                reason = REASON_NEVER_SEEN,
            )
        }

        val deltaMs = nowMs - seen
        if (deltaMs < -FUTURE_CLOCK_SKEW_TOLERANCE_MS) {
            return ChildPresence(
                state = ChildOnlineState.OFFLINE,
                lastSeenMs = seen,
                ageMs = null,
                unreachableSinceMs = maxOf(unreachable, explicitOffline),
                parentLinkConnected = parentLinkConnected,
                evaluatedAtMs = nowMs,
                reason = if (!parentLinkConnected) REASON_PARENT_DISCONNECTED else REASON_FUTURE_CLOCK_SKEW,
            )
        }

        val ageMs = deltaMs.coerceAtLeast(0L)
        if (!parentLinkConnected) {
            return ChildPresence(
                state = ChildOnlineState.OFFLINE,
                lastSeenMs = seen,
                ageMs = ageMs,
                unreachableSinceMs = maxOf(unreachable, explicitOffline),
                parentLinkConnected = false,
                evaluatedAtMs = nowMs,
                reason = REASON_PARENT_DISCONNECTED,
            )
        }
        if (explicitOffline > 0L && explicitOffline >= seen) {
            return ChildPresence(
                state = ChildOnlineState.OFFLINE,
                lastSeenMs = seen,
                ageMs = ageMs,
                unreachableSinceMs = maxOf(unreachable, explicitOffline),
                parentLinkConnected = true,
                evaluatedAtMs = nowMs,
                reason = REASON_EXPLICIT_OFFLINE,
            )
        }
        if (unreachable > 0L && unreachable > seen) {
            return ChildPresence(
                state = ChildOnlineState.OFFLINE,
                lastSeenMs = seen,
                ageMs = ageMs,
                unreachableSinceMs = unreachable,
                parentLinkConnected = true,
                evaluatedAtMs = nowMs,
                reason = REASON_UNREACHABLE,
            )
        }
        if (ageMs < onlineTimeoutMs) {
            return ChildPresence(
                state = ChildOnlineState.ONLINE,
                lastSeenMs = seen,
                ageMs = ageMs,
                unreachableSinceMs = 0L,
                parentLinkConnected = true,
                evaluatedAtMs = nowMs,
                reason = REASON_FRESH_HEARTBEAT,
            )
        }
        return ChildPresence(
            state = ChildOnlineState.OFFLINE,
            lastSeenMs = seen,
            ageMs = ageMs,
            unreachableSinceMs = unreachable,
            parentLinkConnected = true,
            evaluatedAtMs = nowMs,
            reason = REASON_STALE,
        )
    }

    /** Formats elapsed age since last seen into concise human-readable text. */
    fun formatRelativeAge(ageMs: Long): String {
        val sec = (ageMs / 1_000L).coerceAtLeast(0L)
        return when {
            sec < 60L -> "just now"
            sec < 3_600L -> "${sec / 60L}m ago"
            sec < 86_400L -> "${sec / 3_600L}h ${(sec % 3_600L) / 60L}m ago"
            else -> "${sec / 86_400L}d ago"
        }
    }

    /** Returns true when a Tofu relay text reply indicates the child device could not be reached. */
    fun looksLikeUnreachableReply(replyText: String): Boolean =
        replyText.isNotBlank() && UNREACHABLE_REPLY_REGEX.containsMatchIn(replyText)

    /**
     * Validates that a fallback JSON object extracted from a Tofu text reply is an actual child snapshot
     * rather than an error payload (e.g. `{"ok":false,"error":"child offline"}`).
     */
    fun isValidSnapshotFallback(obj: JsonObject): Boolean {
        val okVal = (obj["ok"] as? JsonPrimitive)?.booleanOrNull
        if (okVal == false) return false
        val errEl = obj["error"]
        if (errEl != null && errEl !is JsonNull) {
            val errStr = (errEl as? JsonPrimitive)?.content?.trim()
            if (!errStr.isNullOrEmpty() || errEl !is JsonPrimitive) return false
        }
        val payload = (obj["payload"] as? JsonObject) ?: obj
        return payload.keys.any { it in SNAPSHOT_MARKER_KEYS }
    }
}
