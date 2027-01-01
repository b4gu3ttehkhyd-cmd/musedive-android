// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

class ParentOnlineStatusTest {

    @Test
    fun heartbeatIntervalsAreStrictlyLessThanOnlineTimeout() {
        assertTrue(
            ChildPresencePolicy.HEARTBEAT_AWAKE_INTERVAL_MS < ChildPresencePolicy.ONLINE_TIMEOUT_MS,
            "Awake heartbeat interval must be strictly less than online timeout to avoid false offline",
        )
        assertTrue(
            ChildPresencePolicy.HEARTBEAT_SLEEP_INTERVAL_MS < ChildPresencePolicy.ONLINE_TIMEOUT_MS,
            "Sleep keepalive interval must be strictly less than online timeout to avoid false offline",
        )
        assertTrue(
            ChildPresencePolicy.HEARTBEAT_AWAKE_INTERVAL_MS < ChildPresencePolicy.HEARTBEAT_SLEEP_INTERVAL_MS,
            "Sleep keepalive alarm should exceed awake cooldown so every keepalive wakeup sends a heartbeat",
        )
    }

    @Test
    fun shouldSendChildHeartbeatHandlesFreshBootAndCooldowns() {
        // Fresh boot (uptime 5s < 30s/2m cooldown) MUST still send immediately when sentinel is -1L.
        assertTrue(ChildPresencePolicy.shouldSendChildHeartbeat(lastSentElapsedMs = -1L, nowElapsedMs = 5_000L, force = true))
        assertTrue(ChildPresencePolicy.shouldSendChildHeartbeat(lastSentElapsedMs = -1L, nowElapsedMs = 5_000L, force = false))

        // After sending at t=5_000L, force respects 30s cooldown, periodic respects 2m interval.
        assertFalse(ChildPresencePolicy.shouldSendChildHeartbeat(lastSentElapsedMs = 5_000L, nowElapsedMs = 34_999L, force = true))
        assertTrue(ChildPresencePolicy.shouldSendChildHeartbeat(lastSentElapsedMs = 5_000L, nowElapsedMs = 35_000L, force = true))
        assertFalse(ChildPresencePolicy.shouldSendChildHeartbeat(lastSentElapsedMs = 5_000L, nowElapsedMs = 5_000L + 119_999L, force = false))
        assertTrue(ChildPresencePolicy.shouldSendChildHeartbeat(lastSentElapsedMs = 5_000L, nowElapsedMs = 5_000L + 120_000L, force = false))
    }

    @Test
    fun neverSeenIsUnknownAndNotOnline() {
        val presence = ChildPresencePolicy.evaluate(
            lastSeenMs = 0L,
            nowMs = 1_735_750_000_000L,
            parentLinkConnected = true,
        )
        assertEquals(ChildOnlineState.UNKNOWN, presence.state)
        assertFalse(presence.isOnline)
        assertFalse(presence.isOffline)
        assertFalse(presence.hasBeenSeen)
        assertNull(presence.ageMs)
        assertEquals(ChildPresencePolicy.REASON_NEVER_SEEN, presence.reason)
        assertEquals("Not Seen", presence.statusLabel)
    }

    @Test
    fun freshHeartbeatIsOnlineAndTransitionsToOfflineAtThreshold() {
        val t0 = 1_735_750_000_000L
        val timeout = ChildPresencePolicy.ONLINE_TIMEOUT_MS

        val justNow = ChildPresencePolicy.evaluate(lastSeenMs = t0, nowMs = t0)
        assertEquals(ChildOnlineState.ONLINE, justNow.state)
        assertTrue(justNow.isOnline)
        assertEquals(0L, justNow.ageMs)
        assertEquals(ChildPresencePolicy.REASON_FRESH_HEARTBEAT, justNow.reason)
        assertEquals("Online", justNow.statusLabel)

        val stillFresh = ChildPresencePolicy.evaluate(lastSeenMs = t0, nowMs = t0 + timeout - 1L)
        assertEquals(ChildOnlineState.ONLINE, stillFresh.state)
        assertTrue(stillFresh.isOnline)
        assertEquals(timeout - 1L, stillFresh.ageMs)

        val exactlyStale = ChildPresencePolicy.evaluate(lastSeenMs = t0, nowMs = t0 + timeout)
        assertEquals(ChildOnlineState.OFFLINE, exactlyStale.state)
        assertFalse(exactlyStale.isOnline)
        assertTrue(exactlyStale.isOffline)
        assertEquals(timeout, exactlyStale.ageMs)
        assertEquals(ChildPresencePolicy.REASON_STALE, exactlyStale.reason)
        assertEquals("Offline", exactlyStale.statusLabel)

        val longStale = ChildPresencePolicy.evaluate(lastSeenMs = t0, nowMs = t0 + 30L * 60_000L)
        assertEquals(ChildOnlineState.OFFLINE, longStale.state)
        assertFalse(longStale.isOnline)
        assertEquals(ChildPresencePolicy.REASON_STALE, longStale.reason)
    }

    @Test
    fun slightClockSkewDoesNotCauseFalseOfflineWhileLargeFutureSkewPreventsFalseOnline() {
        val now = 1_735_750_000_000L

        // Child clock 45s slow -> still well inside 5 min window (no false offline).
        val slowChild = ChildPresencePolicy.evaluate(lastSeenMs = now - 45_000L, nowMs = now)
        assertTrue(slowChild.isOnline)
        assertEquals(45_000L, slowChild.ageMs)

        // Parent NTP shifted clock back 30s -> within 60s skew tolerance -> still online, age clamped to 0.
        val slightFuture = ChildPresencePolicy.evaluate(lastSeenMs = now + 30_000L, nowMs = now)
        assertTrue(slightFuture.isOnline)
        assertEquals(0L, slightFuture.ageMs)

        // Poisoned timestamp 10 min in the future -> rejected as OFFLINE (no permanent false online).
        val poisonedFuture = ChildPresencePolicy.evaluate(lastSeenMs = now + 10L * 60_000L, nowMs = now)
        assertFalse(poisonedFuture.isOnline)
        assertEquals(ChildOnlineState.OFFLINE, poisonedFuture.state)
        assertEquals(ChildPresencePolicy.REASON_FUTURE_CLOCK_SKEW, poisonedFuture.reason)

        // Incoming child-reported future timestamp is clamped to parent nowMs on ingestion.
        val clamped = ChildPresencePolicy.resolveReportedLastSeenMs(
            rawMs = now + 2L * 3_600_000L,
            nowMs = now,
        )
        assertEquals(now, clamped)
    }

    @Test
    fun normalizesUnixSecondsToMillisecondsWithoutAlteringZeroOrSmallTestTimestamps() {
        assertEquals(0L, ChildPresencePolicy.normalizeEpochMs(null))
        assertEquals(0L, ChildPresencePolicy.normalizeEpochMs(0L))
        assertEquals(0L, ChildPresencePolicy.normalizeEpochMs(-500L))
        assertEquals(10_500L, ChildPresencePolicy.normalizeEpochMs(10_500L))
        assertEquals(1_735_750_000_000L, ChildPresencePolicy.normalizeEpochMs(1_735_750_000L))
        assertEquals(1_735_750_000_123L, ChildPresencePolicy.normalizeEpochMs(1_735_750_000_123L))

        val snap = ParentSyncJson.decodeSnapshot(
            statusObj = buildJsonObject {
                put("enabled", JsonPrimitive(true))
                put("last_seen_ms", JsonPrimitive(1_735_750_000L))
            },
            appsEl = null,
            syncedAtMs = 1_735_750_005_000L,
        )
        assertEquals(1_735_750_000_000L, snap?.lastSeenMs)
    }

    @Test
    fun unreachableAndExplicitOfflineOverrideFreshLastSeenUntilNewHeartbeatArrives() {
        val t0 = 1_735_750_000_000L

        val afterProbeFail = ChildPresencePolicy.evaluate(
            lastSeenMs = t0,
            nowMs = t0 + 30_000L,
            unreachableSinceMs = t0 + 25_000L,
        )
        assertEquals(ChildOnlineState.OFFLINE, afterProbeFail.state)
        assertFalse(afterProbeFail.isOnline)
        assertEquals(ChildPresencePolicy.REASON_UNREACHABLE, afterProbeFail.reason)
        assertEquals("Offline (Unreachable)", afterProbeFail.statusLabel)

        val afterExplicitOffline = ChildPresencePolicy.evaluate(
            lastSeenMs = t0,
            nowMs = t0 + 10_000L,
            explicitOfflineAtMs = t0 + 5_000L,
        )
        assertEquals(ChildOnlineState.OFFLINE, afterExplicitOffline.state)
        assertEquals(ChildPresencePolicy.REASON_EXPLICIT_OFFLINE, afterExplicitOffline.reason)

        // Recovery: fresh heartbeat newer than failure -> back online.
        val recovered = ChildPresencePolicy.evaluate(
            lastSeenMs = t0 + 40_000L,
            nowMs = t0 + 45_000L,
            unreachableSinceMs = t0 + 25_000L,
            explicitOfflineAtMs = t0 + 5_000L,
        )
        assertEquals(ChildOnlineState.ONLINE, recovered.state)
        assertTrue(recovered.isOnline)
        assertEquals(ChildPresencePolicy.REASON_FRESH_HEARTBEAT, recovered.reason)
    }

    @Test
    fun parentLinkDisconnectedNeverShowsOnline() {
        val t0 = 1_735_750_000_000L
        val seenBefore = ChildPresencePolicy.evaluate(
            lastSeenMs = t0,
            nowMs = t0 + 10_000L,
            parentLinkConnected = false,
        )
        assertFalse(seenBefore.isOnline)
        assertEquals(ChildOnlineState.OFFLINE, seenBefore.state)
        assertEquals(ChildPresencePolicy.REASON_PARENT_DISCONNECTED, seenBefore.reason)
        assertEquals("Parent Offline", seenBefore.statusLabel)

        val neverSeen = ChildPresencePolicy.evaluate(
            lastSeenMs = 0L,
            nowMs = t0,
            parentLinkConnected = false,
        )
        assertFalse(neverSeen.isOnline)
        assertEquals(ChildOnlineState.UNKNOWN, neverSeen.state)
        assertEquals(ChildPresencePolicy.REASON_PARENT_DISCONNECTED, neverSeen.reason)
        assertEquals("Parent Offline", neverSeen.statusLabel)
    }

    @Test
    fun fallbackSnapshotValidationRejectsErrorPayloadsAndAcceptsRealSnapshots() {
        assertFalse(
            ChildPresencePolicy.isValidSnapshotFallback(
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("error", JsonPrimitive("child device is offline"))
                },
            ),
        )
        assertFalse(
            ChildPresencePolicy.isValidSnapshotFallback(
                buildJsonObject {
                    put("error", JsonPrimitive("unreachable"))
                },
            ),
        )
        assertFalse(
            ChildPresencePolicy.isValidSnapshotFallback(
                buildJsonObject {
                    put("status", JsonPrimitive("ok"))
                },
            ),
        )
        assertTrue(
            ChildPresencePolicy.isValidSnapshotFallback(
                buildJsonObject {
                    put("enabled", JsonPrimitive(true))
                    put("enforcement", JsonPrimitive("shizuku_suspend"))
                },
            ),
        )
    }

    @Test
    fun unreachableReplyDetectionDistinguishesOfflineFromScreenLocked() {
        assertTrue(ChildPresencePolicy.looksLikeUnreachableReply("The child phone is currently offline."))
        assertTrue(ChildPresencePolicy.looksLikeUnreachableReply("Device unreachable / timed out"))
        assertTrue(ChildPresencePolicy.looksLikeUnreachableReply("Gadget not connected"))
        assertFalse(ChildPresencePolicy.looksLikeUnreachableReply("Screen is locked, cannot capture screenshot."))
        assertFalse(ChildPresencePolicy.looksLikeUnreachableReply("OK"))
    }

    @Test
    fun deviceOnlineBeaconPreservesValidJsonAndSkipsOversizedStatusInsteadOfTruncating() {
        val compact = """{"enabled":true,"enforcement":"shizuku_suspend","last_seen_ms":1735750000000}"""
        val beacon = ChildRelayPrompt.deviceOnline(
            epochMs = 1_735_750_000_000L,
            lockMode = "none",
            batteryPct = 85,
            charging = false,
            statusJson = compact,
        )
        assertTrue("status_json=$compact" in beacon, "Compact valid JSON should not be mangled into single quotes")
        assertFalse("'" in beacon.substringAfter("status_json="), "JSON keys must remain double-quoted")

        val huge = "{\"enabled\":true,\"pad\":\"${"x".repeat(2000)}\"}"
        val beaconHuge = ChildRelayPrompt.deviceOnline(
            epochMs = 1_735_750_000_000L,
            lockMode = "none",
            batteryPct = 85,
            charging = false,
            statusJson = huge,
        )
        assertFalse("status_json=" in beaconHuge, "Oversized status JSON must be omitted rather than truncated mid-object")
        assertTrue("last_seen_ms=1735750000000" in beaconHuge)
    }

    @Test
    fun formatRelativeAgeProducesExpectedLabels() {
        assertEquals("just now", ChildPresencePolicy.formatRelativeAge(0L))
        assertEquals("just now", ChildPresencePolicy.formatRelativeAge(59_000L))
        assertEquals("1m ago", ChildPresencePolicy.formatRelativeAge(60_000L))
        assertEquals("5m ago", ChildPresencePolicy.formatRelativeAge(5L * 60_000L))
        assertEquals("1h 15m ago", ChildPresencePolicy.formatRelativeAge(75L * 60_000L))
        assertEquals("2d ago", ChildPresencePolicy.formatRelativeAge(48L * 3_600_000L))
    }
}
