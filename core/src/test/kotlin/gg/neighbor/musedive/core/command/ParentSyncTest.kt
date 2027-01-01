// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

class ParentSyncTest {
    @Test
    fun roundTripChildSnapshotEncoding() {
        val original = ChildSnapshot(
            childName = "Maeline's Mate 40 Pro",
            enabled = true,
            enforcement = "shizuku_suspend",
            embeddedServerState = "embedded_running",
            deviceAdminActive = true,
            ownerPinSet = true,
            hideFromRecents = true,
            date = "2026-12-26",
            currentApp = "com.google.android.youtube",
            currentAppLabel = "YouTube",
            adbStartCommand = "adb shell sh /sdcard/Android/data/gg.neighbor.musedive/files/start.sh",
            gamesGroup = ChildGroupUsage(60, 1200),
            socialGroup = ChildGroupUsage(45, 900),
            suspendedPackages = listOf("com.instagram.android"),
            overlayBlockedPackages = emptyList(),
            pendingUnsuspend = emptyList(),
            alerts = listOf(AppLockAlert("settings_guard_triggered", "Blocked uninstall page", 1234L)),
            apps = listOf(
                ChildAppEntry(
                    packageName = "com.google.android.youtube",
                    label = "YouTube",
                    group = AppGroup.UNGROUPED,
                    detectedGroup = AppGroup.UNGROUPED,
                    mode = AppOverrideMode.LIMIT,
                    usedSeconds = 600,
                    limitMinutes = 20,
                    locked = false,
                    suspended = false,
                ),
            ),
            syncedAtMs = 9999L,
        )

        val encoded = ParentSyncJson.encodeSnapshot(original)
        val decoded = ParentSyncJson.decodeSnapshot(encoded, null)
        assertNotNull(decoded)
        assertEquals(original, decoded)
    }

    @Test
    fun extractsJsonFromFencedTofuReply() {
        val reply = """
            Synced snapshot:
            ```json
            {"enabled":true,"enforcement":"shizuku_suspend","current_app":"com.instagram.android"}
            ```
        """.trimIndent()
        val obj = ParentSyncJson.extractJsonObjectFromReply(reply)
        assertNotNull(obj)
        val snap = ParentSyncJson.decodeSnapshot(obj, null, childNameFallback = "Mate 40 Pro", syncedAtMs = 500L)
        assertNotNull(snap)
        assertEquals("shizuku_suspend", snap.enforcement)
        assertEquals("com.instagram.android", snap.currentApp)
        assertEquals("Mate 40 Pro", snap.childName)
    }

    @Test
    fun promptBuildersIncludeReqIdAndTarget() {
        val refresh = ParentRelayPrompt.refreshSnapshot("req-1", "Maeline's Mate 40 Pro")
        assertTrue("req=req-1" in refresh)
        assertTrue("Maeline's Mate 40 Pro" in refresh)
        assertTrue("phone.parent_sync" in refresh)

        val action = ParentRelayPrompt.appLockAction(
            "req-2",
            "Mate 40 Pro",
            buildJsonObject {
                put("action", JsonPrimitive("set_limit"))
                put("package", JsonPrimitive("com.google.android.youtube"))
                put("minutes", JsonPrimitive(20))
            },
        )
        assertTrue("set_limit" in action)
        assertTrue("com.google.android.youtube" in action)
    }

    @Test
    fun roundTripLockAllScheduleExtraTimeAndOnlineBeacon() {
        val original = ChildSnapshot(
            childName = "Maeline's Mate 40 Pro",
            syncedAtMs = 10_000L,
            lastSeenMs = 10_500L,
            lockAll = LockAllState(
                active = true,
                mode = LockAllMode.EXCEPT_CAMERA_GALLERY,
                appliedAtMs = 9_000L,
                blockedCount = 47,
                totalCount = 48,
                failedCount = 1,
                failedPackages = listOf("com.example.fail"),
                source = "manual",
                requestId = "r1",
                lastRestoreAtMs = 8_000L,
                lastRestoreRestoredCount = 45,
                lastRestoreFailedCount = 2,
                lastRestoreFailedPackages = listOf("com.example.stuck1", "com.example.stuck2"),
            ),
            schedule = LockSchedule(enabled = true, nightLockTime = "23:30", morningUnlockTime = "06:00"),
            extraTime = ExtraTimeState("2026-12-29", mapOf(ExtraTimeState.TARGET_GAMES to 15)),
            batteryPct = 82,
            charging = true,
            batteryOptIgnored = true,
            wifiLockHeld = true,
            usageSource = "usage_stats",
        )
        val decoded = ParentSyncJson.decodeSnapshot(ParentSyncJson.encodeSnapshot(original), null)
        assertNotNull(decoded)
        assertEquals(original, decoded)

        val beacon = ChildRelayPrompt.deviceOnline(10_500L, "except_camera_gallery", 82, true)
        assertTrue("action=\"child_online\"" in beacon)
        assertTrue("battery_pct=82" in beacon)
    }
}
