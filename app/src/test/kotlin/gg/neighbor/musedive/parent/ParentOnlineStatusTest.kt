// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.parent

import gg.neighbor.musedive.AppPrefs
import gg.neighbor.musedive.core.command.ChildOnlineState
import gg.neighbor.musedive.core.command.ChildPresencePolicy
import gg.neighbor.musedive.core.command.ChildSnapshot
import gg.neighbor.musedive.core.command.ParentSyncJson
import gg.neighbor.musedive.core.link.ParentRelayTurn
import gg.neighbor.musedive.ui.ParentPresenceUi
import gg.neighbor.musedive.ui.theme.Signal
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ParentOnlineStatusTest {

    private lateinit var prefs: AppPrefs
    private var fakeNowMs: Long = 1_735_750_000_000L

    @Before
    fun setUp() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        prefs = AppPrefs(ctx)
        prefs.setParentMode(true)
        fakeNowMs = 1_735_750_000_000L
    }

    private fun newController(
        initialConnected: Boolean = true,
        relay: (suspend (UUID, String, () -> Boolean, (String) -> Unit) -> ParentRelayTurn.Outcome)? = null,
    ): ParentSyncController = ParentSyncController(
        context = RuntimeEnvironment.getApplication(),
        prefsOverride = prefs,
        nowMsProvider = { fakeNowMs },
        relayExecutor = relay,
        initialParentLinkConnected = initialConnected,
        enableStaleTicker = false,
    )

    private fun assertUiAndHealthConsistent(controller: ParentSyncController) {
        val presence = controller.childPresence.value
        val snap = controller.snapshot.value
        val ui = ParentPresenceUi.from(presence, batteryPct = snap?.batteryPct, charging = snap?.charging)
        val health = controller.parentSyncHealthJson()

        assertEquals("UI isOnline must match controller ChildPresence", presence.isOnline, ui.isOnline)
        assertEquals("Health child_online must match controller ChildPresence", presence.isOnline, health["child_online"]!!.jsonPrimitive.boolean)
        assertEquals("Health child_presence must match wire state", presence.state.wire, health["child_presence"]!!.jsonPrimitive.content)
        assertEquals("Health child_last_seen_ms must match presence", presence.lastSeenMs, health["child_last_seen_ms"]!!.jsonPrimitive.long)
        assertEquals("UI statusLabel must match presence statusLabel", presence.statusLabel, ui.statusLabel)
    }

    @Test
    fun freshHeartbeatThenStaleTransitionThenRecovery() = runBlocking {
        val controller = newController(initialConnected = true)

        // Initially never seen -> UNKNOWN, not online.
        assertEquals(ChildOnlineState.UNKNOWN, controller.childPresence.value.state)
        assertFalse(controller.isChildOnline)
        assertUiAndHealthConsistent(controller)

        // Fresh heartbeat arrives -> ONLINE.
        val res1 = controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("child_online"))
                put("last_seen_ms", JsonPrimitive(fakeNowMs))
                put("battery_pct", JsonPrimitive(78))
                put("charging", JsonPrimitive(true))
            },
        )
        assertTrue(res1["ok"]!!.jsonPrimitive.boolean)
        assertEquals(ChildOnlineState.ONLINE, controller.childPresence.value.state)
        assertTrue(controller.isChildOnline)
        assertEquals(fakeNowMs, controller.childLastSeenMs.value)
        assertUiAndHealthConsistent(controller)

        val onlineUi = ParentPresenceUi.from(controller.childPresence.value)
        assertEquals("ONLINE", onlineUi.badgeText)
        assertEquals(Signal.done, onlineUi.lampColor)
        assertTrue(onlineUi.lampLit)

        // 4 minutes later (< 5 min threshold) -> still ONLINE (no false offline).
        fakeNowMs += 4L * 60_000L
        controller.refreshPresence()
        assertEquals(ChildOnlineState.ONLINE, controller.childPresence.value.state)
        assertTrue(controller.isChildOnline)
        assertUiAndHealthConsistent(controller)

        // 1 more minute (5 min elapsed >= threshold) -> transitions to OFFLINE (no false online).
        fakeNowMs += 60_000L
        controller.refreshPresence()
        assertEquals(ChildOnlineState.OFFLINE, controller.childPresence.value.state)
        assertFalse(controller.isChildOnline)
        assertEquals(ChildPresencePolicy.REASON_STALE, controller.childPresence.value.reason)
        assertUiAndHealthConsistent(controller)

        val offlineUi = ParentPresenceUi.from(controller.childPresence.value)
        assertEquals("OFFLINE", offlineUi.badgeText)
        assertEquals(Signal.stop, offlineUi.lampColor)

        // Child reconnects with fresh heartbeat -> immediately recovers to ONLINE.
        fakeNowMs += 10_000L
        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("child_online"))
                put("last_seen_ms", JsonPrimitive(fakeNowMs))
            },
        )
        assertEquals(ChildOnlineState.ONLINE, controller.childPresence.value.state)
        assertTrue(controller.isChildOnline)
        assertEquals(ChildPresencePolicy.REASON_FRESH_HEARTBEAT, controller.childPresence.value.reason)
        assertUiAndHealthConsistent(controller)
    }

    @Test
    fun staleCachedDataOnRestartStartsOfflineNotOnline() {
        val oldTime = fakeNowMs - 20L * 60_000L
        val oldSnap = ChildSnapshot(
            childName = "Kid Phone",
            syncedAtMs = oldTime,
            lastSeenMs = oldTime,
        )
        prefs.saveParentSnapshotJson(ParentSyncJson.encodeSnapshot(oldSnap).toString())
        prefs.saveParentChildLastSeenMs(oldTime)

        val controller = newController(initialConnected = true)
        assertEquals(ChildOnlineState.OFFLINE, controller.childPresence.value.state)
        assertFalse(controller.isChildOnline)
        assertEquals(ChildPresencePolicy.REASON_STALE, controller.childPresence.value.reason)
        assertEquals(oldTime, controller.childPresence.value.lastSeenMs)
        assertUiAndHealthConsistent(controller)
    }

    @Test
    fun poisonedFutureCachedTimestampNeverShowsOnlineAndHealsOnFreshHeartbeat() = runBlocking {
        val poisonedFuture = fakeNowMs + 2L * 3_600_000L
        val badSnap = ChildSnapshot(
            childName = "Kid Phone",
            syncedAtMs = poisonedFuture,
            lastSeenMs = poisonedFuture,
        )
        prefs.saveParentSnapshotJson(ParentSyncJson.encodeSnapshot(badSnap).toString())
        prefs.saveParentChildLastSeenMs(poisonedFuture)

        val controller = newController(initialConnected = true)
        assertFalse("Poisoned future timestamp must not show false online", controller.isChildOnline)
        assertEquals(ChildOnlineState.OFFLINE, controller.childPresence.value.state)
        assertEquals(ChildPresencePolicy.REASON_FUTURE_CLOCK_SKEW, controller.childPresence.value.reason)
        assertUiAndHealthConsistent(controller)

        // Fresh heartbeat heals the poisoned persisted timestamp.
        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("child_online"))
                put("last_seen_ms", JsonPrimitive(fakeNowMs))
            },
        )
        assertTrue(controller.isChildOnline)
        assertEquals(fakeNowMs, controller.childLastSeenMs.value)
        assertEquals(fakeNowMs, controller.snapshot.value?.lastSeenMs)
        assertUiAndHealthConsistent(controller)
    }

    @Test
    fun fastChildClockIsClampedAndSlowChildClockOnLiveSnapshotStillShowsOnline() = runBlocking {
        val controller = newController(initialConnected = true)

        // Child clock 2 hours ahead in child_online -> clamped to fakeNowMs, expires cleanly after 5 min.
        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("child_online"))
                put("last_seen_ms", JsonPrimitive(fakeNowMs + 2L * 3_600_000L))
            },
        )
        assertTrue(controller.isChildOnline)
        assertEquals(fakeNowMs, controller.childLastSeenMs.value)

        fakeNowMs += ChildPresencePolicy.ONLINE_TIMEOUT_MS
        controller.refreshPresence()
        assertFalse("Clamped timestamp must transition to offline at threshold", controller.isChildOnline)

        // Live push_snapshot from child whose local clock is 15 minutes slow -> parent receipt time proves child is online now!
        val slowChildClock = fakeNowMs - 15L * 60_000L
        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("push_snapshot"))
                put(
                    "status_json",
                    buildJsonObject {
                        put("enabled", JsonPrimitive(true))
                        put("enforcement", JsonPrimitive("shizuku_suspend"))
                        put("last_seen_ms", JsonPrimitive(slowChildClock))
                    },
                )
            },
        )
        assertTrue("Live push_snapshot must mark child online even if child clock is slow", controller.isChildOnline)
        assertEquals(fakeNowMs, controller.childLastSeenMs.value)
        assertUiAndHealthConsistent(controller)
    }

    @Test
    fun secondsTimestampAndStaleDelayedBeaconAreHandledAccurately() = runBlocking {
        val controller = newController(initialConnected = true)

        // 10-digit Unix seconds timestamp 30 seconds ago -> normalized to ms -> ONLINE.
        val thirtySecAgoSeconds = (fakeNowMs - 30_000L) / 1_000L
        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("child_online"))
                put("last_seen_ms", JsonPrimitive(thirtySecAgoSeconds))
            },
        )
        assertTrue(controller.isChildOnline)
        assertEquals(thirtySecAgoSeconds * 1_000L, controller.childLastSeenMs.value)

        // Advance past offline threshold.
        fakeNowMs += 10L * 60_000L
        controller.refreshPresence()
        assertFalse(controller.isChildOnline)

        // A stale delayed child_online beacon carrying an old timestamp (8 min ago) must NOT mark child online.
        val staleDelayedMs = fakeNowMs - 8L * 60_000L
        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("child_online"))
                put("last_seen_ms", JsonPrimitive(staleDelayedMs))
            },
        )
        assertFalse("Stale delayed beacon must not falsely resurrect offline child", controller.isChildOnline)
        assertEquals(ChildOnlineState.OFFLINE, controller.childPresence.value.state)
        assertUiAndHealthConsistent(controller)
    }

    @Test
    fun failedLiveProbeMarksOnlineChildOfflineImmediatelyAndRecoversOnNextHeartbeat() = runBlocking {
        var nextOutcome: ParentRelayTurn.Outcome = ParentRelayTurn.Outcome.Completed(emptyList(), satisfiedByPush = false)
        val controller = newController(
            initialConnected = true,
            relay = { _, _, _, onReply ->
                if (nextOutcome is ParentRelayTurn.Outcome.Completed) {
                    (nextOutcome as ParentRelayTurn.Outcome.Completed).replies.forEach(onReply)
                }
                nextOutcome
            },
        )

        // Child sends fresh heartbeat -> ONLINE.
        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("child_online"))
                put("last_seen_ms", JsonPrimitive(fakeNowMs))
            },
        )
        assertTrue(controller.isChildOnline)

        // 20s later, parent taps Refresh Now and child times out -> immediately OFFLINE (unreachable).
        fakeNowMs += 20_000L
        nextOutcome = ParentRelayTurn.Outcome.Completed(emptyList(), satisfiedByPush = false)
        val okTimeout = controller.probeChildSnapshot()
        assertFalse(okTimeout)
        assertFalse("Timed-out live probe must transition child to offline immediately", controller.isChildOnline)
        assertEquals(ChildOnlineState.OFFLINE, controller.childPresence.value.state)
        assertEquals(ChildPresencePolicy.REASON_UNREACHABLE, controller.childPresence.value.reason)
        assertUiAndHealthConsistent(controller)

        // Child recovers with a heartbeat (even with slight 10s backward clock skew) -> back ONLINE.
        fakeNowMs += 15_000L
        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("child_online"))
                put("last_seen_ms", JsonPrimitive(fakeNowMs - 10_000L))
            },
        )
        assertTrue(controller.isChildOnline)
        assertEquals(ChildPresencePolicy.REASON_FRESH_HEARTBEAT, controller.childPresence.value.reason)
        assertUiAndHealthConsistent(controller)
    }

    @Test
    fun errorJsonFallbackReplyIsRejectedAndDoesNotCauseFalseOnline() = runBlocking {
        val controller = newController(
            initialConnected = true,
            relay = { _, _, _, onReply ->
                val errorReply = """{"ok":false,"error":"Child phone is offline"}"""
                onReply(errorReply)
                ParentRelayTurn.Outcome.Completed(listOf(errorReply), satisfiedByPush = false)
            },
        )

        val ok = controller.probeChildSnapshot()
        assertFalse("Error JSON reply must not be treated as a valid snapshot", ok)
        assertFalse("Error JSON reply must never mark child online", controller.isChildOnline)
        assertEquals(ChildOnlineState.OFFLINE, controller.childPresence.value.state)
        assertEquals(0L, controller.childLastSeenMs.value)
        assertUiAndHealthConsistent(controller)
    }

    @Test
    fun lockedScreenScreenshotRefusalDoesNotFalselyMarkOnlineChildOffline() = runBlocking {
        var replyText = "The phone screen is locked, cannot capture front screen."
        val controller = newController(
            initialConnected = true,
            relay = { _, _, _, onReply ->
                onReply(replyText)
                ParentRelayTurn.Outcome.Completed(listOf(replyText), satisfiedByPush = false)
            },
        )

        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("child_online"))
                put("last_seen_ms", JsonPrimitive(fakeNowMs))
            },
        )
        assertTrue(controller.isChildOnline)

        // Screenshot refused because screen is locked -> child is still online!
        fakeNowMs += 10_000L
        assertFalse(controller.probeFrontFrame())
        assertTrue("Screen-locked screenshot refusal must not cause false offline", controller.isChildOnline)

        // Screenshot reply explicitly says child is offline -> marks child offline!
        fakeNowMs += 10_000L
        replyText = "Cannot capture: child device is offline."
        assertFalse(controller.probeFrontFrame())
        assertFalse(controller.isChildOnline)
        assertEquals(ChildPresencePolicy.REASON_UNREACHABLE, controller.childPresence.value.reason)
    }

    @Test
    fun explicitOfflineAndParentLinkDisconnectUpdatePresenceConsistently() = runBlocking {
        val controller = newController(initialConnected = true)

        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("child_online"))
                put("last_seen_ms", JsonPrimitive(fakeNowMs))
            },
        )
        assertTrue(controller.isChildOnline)

        // Explicit online=false via child_online -> OFFLINE.
        fakeNowMs += 5_000L
        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("child_online"))
                put("online", JsonPrimitive(false))
            },
        )
        assertFalse(controller.isChildOnline)
        assertEquals(ChildPresencePolicy.REASON_EXPLICIT_OFFLINE, controller.childPresence.value.reason)
        assertUiAndHealthConsistent(controller)

        // Recover via push_frame.
        fakeNowMs += 5_000L
        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("push_frame"))
                put("jpeg_base64", JsonPrimitive("AAAA"))
                put("width", JsonPrimitive(100))
                put("height", JsonPrimitive(200))
            },
        )
        assertTrue(controller.isChildOnline)

        // Parent disconnects from Muse -> not online, UI shows PARENT OFFLINE.
        fakeNowMs += 5_000L
        controller.onParentLinkDisconnected()
        assertFalse(controller.isChildOnline)
        assertEquals(ChildPresencePolicy.REASON_PARENT_DISCONNECTED, controller.childPresence.value.reason)
        val parentOffUi = ParentPresenceUi.from(controller.childPresence.value)
        assertEquals("PARENT OFFLINE", parentOffUi.badgeText)
        assertEquals(Signal.hero, parentOffUi.lampColor)
        assertUiAndHealthConsistent(controller)

        // Parent reconnects while lastSeen is still fresh -> back ONLINE.
        fakeNowMs += 5_000L
        controller.onParentLinkConnected()
        assertTrue(controller.isChildOnline)
        assertUiAndHealthConsistent(controller)
    }

    @Test
    fun pushAlertMarksChildOnlineWithoutClobberingSnapshotSyncedAtMs() = runBlocking {
        val controller = newController(initialConnected = true)

        val snapTime = fakeNowMs
        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("push_snapshot"))
                put(
                    "status_json",
                    buildJsonObject {
                        put("enabled", JsonPrimitive(true))
                        put("enforcement", JsonPrimitive("shizuku_suspend"))
                    },
                )
            },
        )
        assertEquals(snapTime, controller.snapshot.value?.syncedAtMs)

        // 10 min later -> child stale -> offline.
        fakeNowMs += 10L * 60_000L
        controller.refreshPresence()
        assertFalse(controller.isChildOnline)

        // Child pushes tamper alert -> child is online now, but syncedAtMs stays at original snapshot time.
        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("push_alert"))
                put("code", JsonPrimitive("tamper_attempt:settings"))
                put("message", JsonPrimitive("Blocked settings"))
                put("epoch_ms", JsonPrimitive(fakeNowMs))
            },
        )
        assertTrue(controller.isChildOnline)
        assertEquals(fakeNowMs, controller.childLastSeenMs.value)
        assertEquals(snapTime, controller.snapshot.value?.syncedAtMs)
        assertUiAndHealthConsistent(controller)
    }

    @Test
    fun staleTickerAutomaticallyTransitionsToOfflineWithoutManualRefresh() = runBlocking {
        val controller = ParentSyncController(
            context = RuntimeEnvironment.getApplication(),
            prefsOverride = prefs,
            nowMsProvider = { fakeNowMs },
            relayExecutor = null,
            initialParentLinkConnected = true,
            enableStaleTicker = true,
            staleCheckIntervalMs = 20L,
        )

        controller.handleParentSync(
            buildJsonObject {
                put("action", JsonPrimitive("child_online"))
                put("last_seen_ms", JsonPrimitive(fakeNowMs))
            },
        )
        assertTrue(controller.isChildOnline)

        // Advance clock past ONLINE_TIMEOUT_MS WITHOUT calling refreshPresence() manually.
        fakeNowMs += ChildPresencePolicy.ONLINE_TIMEOUT_MS + 1_000L
        val deadline = System.currentTimeMillis() + 2_000L
        while (controller.childPresence.value.isOnline && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L)
        }
        assertFalse(
            "Background stale ticker must transition child to offline automatically without manual refresh",
            controller.childPresence.value.isOnline,
        )
        assertEquals(ChildOnlineState.OFFLINE, controller.childPresence.value.state)
        assertEquals(ChildPresencePolicy.REASON_STALE, controller.childPresence.value.reason)
        assertUiAndHealthConsistent(controller)
    }
}
